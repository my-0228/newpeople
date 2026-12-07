package com.freshman.controller;

import com.freshman.config.MailProperties;
import com.freshman.entity.User;
import com.freshman.service.EmailCodeService;
import com.freshman.service.UserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.Map;

/**
 * 忘记密码控制器（邮箱验证码版）
 *
 * 功能：登录页的"忘记密码"入口 —— **单步表单**：用户名 + 邮箱 + 新密码 + 确认密码 + 验证码
 *       一次填完；点"获取验证码"把验证码发到该账号登记的邮箱；验证码正确才能改密码。
 *
 * 两个端点：
 *   POST /forgot-password/send-code  获取验证码（返回 JSON，就地提示，不跳转、不清空已填内容）
 *   POST /forgot-password            提交重置（校验验证码，通过才改密码）
 *
 * 权限：无需登录（/forgot-password 已在 SecurityConfig 中 permitAll）。
 *       这是刻意为之：忘记密码的用户按定义就是登不进来的人。
 *
 * 为什么验证码要发往**数据库里登记的邮箱**（而不是用户填的）：
 *   用户填写的邮箱只用于"确认你是这个账号的主人"，真正的收件地址取自库中记录。
 *   否则攻击者把邮箱填成自己的，就能收到验证码并改掉别人的密码。
 *
 * 所属模块：系统管理 / 用户模块
 * @author AI Module Team
 * @version 1.0
 */
@Controller
public class PasswordResetController {

    private static final Logger log = LoggerFactory.getLogger(PasswordResetController.class);

    private final UserService userService;
    private final EmailCodeService emailCodeService;
    private final MailProperties mailProperties;

    public PasswordResetController(UserService userService,
                                   EmailCodeService emailCodeService,
                                   MailProperties mailProperties) {
        this.userService = userService;
        this.emailCodeService = emailCodeService;
        this.mailProperties = mailProperties;
    }

    /** 忘记密码页面 */
    @GetMapping("/forgot-password")
    public String page(Model model) {
        // 页面据此决定是否展示验证码输入框与"获取验证码"按钮
        model.addAttribute("mailEnabled", mailProperties.isEnabled());
        return "forgot-password";
    }

    /**
     * 获取验证码：校验用户名与邮箱是否属于同一账号，通过则发码到**库中登记的邮箱**。
     *
     * 本端点返回 **JSON**（而不是重定向）—— 因为页面上是"一个表单填完所有内容"的单步布局，
     * 点"获取验证码"只应就地给出提示，**不能把用户已填的密码清空、也不能跳转页面**。
     * 前端用 fetch 调用它，把 message 显示在提示条上。
     *
     * 安全考量：本步必须告诉用户"用户名与邮箱不匹配"才能继续操作，
     * 因此不可避免地会泄露"某用户名是否注册"。这是验证码方案的固有取舍。
     * 缓解手段：提示语统一（不区分"用户名不存在"与"邮箱不匹配"），且失败计入限流。
     */
    @PostMapping("/forgot-password/send-code")
    @ResponseBody
    public Map<String, Object> sendCode(@RequestParam(required = false) String username,
                                        @RequestParam(required = false) String email) {
        if (!mailProperties.isEnabled()) {
            return Map.of("success", false,
                    "message", "系统未启用邮箱验证码功能，请直接填写新密码重置");
        }

        // 身份校验：用户名 + 邮箱必须属于同一账号
        UserService.ResetResult check = userService.verifyIdentityForReset(username, email);
        if (!check.isSuccess()) {
            return Map.of("success", false, "message", check.message());
        }

        // 收件地址**取自数据库**（上一步已确认它与用户输入一致）
        User target = userService.findByUsername(username == null ? "" : username.trim());
        if (target == null || target.getEmail() == null || target.getEmail().isBlank()) {
            // 理论上不可达（身份校验已通过），但绝不假设 —— 宁可报错也不发错地址
            log.warn("[忘记密码] 身份校验通过但取不到登记邮箱，已拒绝发送验证码");
            return Map.of("success", false,
                    "message", "该账号未登记邮箱，无法发送验证码，请联系管理员");
        }

        EmailCodeService.SendResult sent = emailCodeService.sendCode(target.getEmail());
        return Map.of("success", sent.success(), "message", sent.message());
    }

    /**
     * 提交重置：校验验证码 + 重置密码
     *
     * 单步布局下这是**唯一**会真正改密的入口。校验顺序由 Service 保证：
     * 用户名/邮箱/账号状态 → 邮箱验证码 → 新密码规则 → 才写库。
     *
     * 结果分流：
     *  - 成功 → 重定向到登录页，带 success 提示（并回显账号名，让用户知道改的是哪个账号）
     *  - 失败 → 重定向回忘记密码页，带 error 提示（原因由 Service 给出，已做信息收敛）
     *
     * 为什么用"重定向 + flash"而不是直接返回视图：
     *  与项目既有写法（HomeController.doRegister / UserController.changePassword）保持一致，
     *  同时避免用户刷新页面时重复提交表单。
     */
    @PostMapping("/forgot-password")
    public String reset(@RequestParam(required = false) String username,
                        @RequestParam(required = false) String email,
                        @RequestParam(required = false) String verifyCode,
                        @RequestParam(required = false) String newPassword,
                        @RequestParam(required = false) String confirmPassword,
                        RedirectAttributes ra) {

        UserService.ResetResult result =
                userService.resetPasswordByEmail(username, email, verifyCode, newPassword, confirmPassword);

        if (result.isSuccess()) {
            ra.addFlashAttribute("success", result.message());
            // 回显用户名：登录页可用它预填用户名，省去用户再想一遍账号名
            ra.addFlashAttribute("resetUsername", result.username());
            return "redirect:/login";
        }

        ra.addFlashAttribute("error", result.message());
        // 回填用户名与邮箱，避免用户重新输入（密码与验证码刻意不回填）
        ra.addFlashAttribute("username", username);
        ra.addFlashAttribute("email", email);
        return "redirect:/forgot-password";
    }
}
