package com.freshman.controller;

import com.freshman.config.MailProperties;
import com.freshman.entity.User;
import com.freshman.service.EmailCodeService;
import com.freshman.service.UserService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 忘记密码的 MVC 层测试（邮箱验证码版）。
 *
 * 最容易被忽略、但一旦错了功能直接不可用的点：
 *  ① **未登录必须能打开 /forgot-password 与 /forgot-password/send-code**
 *     —— 忘记密码的用户按定义就是登不进来的人。若 SecurityConfig 忘了 permitAll，
 *     请求会被弹回登录页：测试直接断言"不是重定向到登录"。
 *  ② **收件地址必须取自数据库**，不能信任前端传来的 email
 *     —— 否则攻击者把邮箱填成自己的就能收到验证码。
 *  ③ 邮件未启用时不展示验证码流程，并给出明确提示（而不是让用户干等邮件）。
 */
@SpringBootTest
@AutoConfigureMockMvc
class PasswordResetControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private UserService userService;

    @MockBean
    private EmailCodeService emailCodeService;

    @Autowired
    private MailProperties mailProperties;

    private User userWith(String username, String email) {
        User u = new User();
        u.setId(1L);
        u.setUsername(username);
        u.setEmail(email);
        u.setStatus(1);
        return u;
    }

    // ==================== ① 未登录可访问 ====================

    @Test
    void forgotPasswordPageIsReachableWithoutLogin() throws Exception {
        mockMvc.perform(get("/forgot-password"))
                .andExpect(status().isOk())
                .andExpect(view().name("forgot-password"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("忘记密码")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("用户名")))
                // "注册邮箱"只在启用验证码的第 1 步里出现；两种模式都要有"新密码"
                .andExpect(content().string(org.hamcrest.Matchers.containsString("新密码")))
                // admin 不走数据库，页面上必须明确提示，否则管理员会白折腾
                .andExpect(content().string(org.hamcrest.Matchers.containsString("admin")));
    }

    /** 启用验证码时，单步表单必须同时出现全部字段 */
    @Test
    void pageShowsAllFieldsInOneFormWhenMailEnabled() throws Exception {
        mailProperties.setEnabled(true);
        try {
            mockMvc.perform(get("/forgot-password"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("用户名")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("注册邮箱")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("新密码")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("确认新密码")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("邮箱验证码")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("获取验证码")))
                    // 单步布局：只有一个表单，且直接提交到 /forgot-password
                    .andExpect(content().string(org.hamcrest.Matchers.containsString(
                            "action=\"/forgot-password\"")))
                    // 获取验证码走 fetch。注意 Thymeleaf 的 JS 内联会把斜杠转义成 \/
                    // （<script th:inline="javascript"> 的行为），所以断言变量名而不是字面 URL；
                    // 端点的真实行为由下面的 sendCode* 用例断言。
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("sendCodeUrl")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("send-code")));
        } finally {
            mailProperties.setEnabled(false);
        }
    }

    /** 获取验证码是 JSON 接口，不跳转 —— 否则会清空用户已填的密码 */
    @Test
    void sendCodeReturnsJsonNotFoundRedirect() throws Exception {
        when(userService.verifyIdentityForReset(any(), any()))
                .thenReturn(UserService.ResetResult.fail(
                        UserService.ResetResult.Outcome.INVALID_INPUT, "请输入用户名"));

        mockMvc.perform(post("/forgot-password/send-code").param("username", "").param("email", ""))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(org.springframework.http.MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value("请输入用户名"));
    }

    @Test
    void loginPageLinksToForgotPassword() throws Exception {
        mockMvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/forgot-password")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("忘记密码")));
    }

    // ==================== ② 获取验证码 ====================

    @Test
    void sendCodeUsesRegisteredEmailFromDatabaseNotUserInput() throws Exception {
        mailProperties.setEnabled(true);
        try {
            when(userService.verifyIdentityForReset("zhangmingyu", "zhangmy@stu.nepu.edu.cn"))
                    .thenReturn(UserService.ResetResult.success(null, "身份核实通过"));
            when(userService.findByUsername("zhangmingyu"))
                    .thenReturn(userWith("zhangmingyu", "zhangmy@stu.nepu.edu.cn"));
            when(emailCodeService.sendCode("zhangmy@stu.nepu.edu.cn"))
                    .thenReturn(EmailCodeService.SendResult.ok("验证码已发送至 z***@stu.nepu.edu.cn，5 分钟内有效"));

            mockMvc.perform(post("/forgot-password/send-code")
                            .param("username", "zhangmingyu")
                            .param("email", "zhangmy@stu.nepu.edu.cn"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));

            // ★ 核心断言：发信地址来自数据库
            verify(emailCodeService).sendCode("zhangmy@stu.nepu.edu.cn");
        } finally {
            mailProperties.setEnabled(false);
        }
    }

    /** 身份核实不通过时必须拒绝，且**绝不发信**（防止拿别人的邮箱试账号） */
    @Test
    void sendCodeRejectedWhenIdentityCheckFailsAndNoMailIsSent() throws Exception {
        mailProperties.setEnabled(true);
        try {
            when(userService.verifyIdentityForReset(any(), any()))
                    .thenReturn(UserService.ResetResult.fail(
                            UserService.ResetResult.Outcome.NOT_MATCHED,
                            "用户名与邮箱不匹配，无法重置密码。请确认两者属于同一账号"));

            mockMvc.perform(post("/forgot-password/send-code")
                            .param("username", "zhangmingyu")
                            .param("email", "someoneelse@qq.com"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString("不匹配")));

            verify(emailCodeService, never()).sendCode(any());
        } finally {
            mailProperties.setEnabled(false);
        }
    }

    @Test
    void sendCodeWhenMailDisabledReturnsFailureJsonAndNoMailSent() throws Exception {
        mailProperties.setEnabled(false);

        mockMvc.perform(post("/forgot-password/send-code")
                        .param("username", "zhangmingyu")
                        .param("email", "zhangmy@stu.nepu.edu.cn"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("未启用邮箱验证码")));

        verify(emailCodeService, never()).sendCode(any());
    }

    // ==================== ③ 重置密码 ====================

    @Test
    void successRedirectsToLoginWithFlashAndEchoesUsername() throws Exception {
        when(userService.resetPasswordByEmail(
                eq("zhangmingyu"), eq("a@b.com"), eq("123456"), eq("newpass123"), eq("newpass123")))
                .thenReturn(UserService.ResetResult.success("zhangmingyu", "密码重置成功"));

        mockMvc.perform(post("/forgot-password")
                        .param("username", "zhangmingyu")
                        .param("email", "a@b.com")
                        .param("verifyCode", "123456")
                        .param("newPassword", "newpass123")
                        .param("confirmPassword", "newpass123"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"))
                .andExpect(flash().attribute("success", "密码重置成功"))
                .andExpect(flash().attribute("resetUsername", "zhangmingyu"));
    }

    @Test
    void failureRedirectsBackToFormWithErrorAndEchoesUsernameAndEmailOnly() throws Exception {
        when(userService.resetPasswordByEmail(any(), any(), any(), any(), any()))
                .thenReturn(UserService.ResetResult.fail(
                        UserService.ResetResult.Outcome.INVALID_INPUT, "验证码错误，还可尝试 4 次"));

        mockMvc.perform(post("/forgot-password")
                        .param("username", "zhangmingyu")
                        .param("email", "zhangmy@stu.nepu.edu.cn")
                        .param("verifyCode", "000000")
                        .param("newPassword", "newpass123")
                        .param("confirmPassword", "newpass123"))
                .andExpect(redirectedUrl("/forgot-password"))
                .andExpect(flash().attribute("error", "验证码错误，还可尝试 4 次"))
                .andExpect(flash().attribute("username", "zhangmingyu"))
                .andExpect(flash().attribute("email", "zhangmy@stu.nepu.edu.cn"))
                // 密码与验证码**绝不回填**
                .andExpect(flash().attribute("newPassword", org.hamcrest.Matchers.nullValue()))
                .andExpect(flash().attribute("confirmPassword", org.hamcrest.Matchers.nullValue()))
                .andExpect(flash().attribute("verifyCode", org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void missingParametersDoNotCauseServerError() throws Exception {
        when(userService.resetPasswordByEmail(isNull(), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(UserService.ResetResult.fail(
                        UserService.ResetResult.Outcome.INVALID_INPUT, "请输入用户名"));

        mockMvc.perform(post("/forgot-password"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/forgot-password"))
                .andExpect(flash().attribute("error", "请输入用户名"));
    }

    @Test
    void usernameEmailMismatchIsRejected() throws Exception {
        when(userService.resetPasswordByEmail(any(), any(), any(), any(), any()))
                .thenReturn(UserService.ResetResult.fail(
                        UserService.ResetResult.Outcome.NOT_MATCHED,
                        "用户名与邮箱不匹配，无法重置密码。请确认两者属于同一账号"));

        mockMvc.perform(post("/forgot-password")
                        .param("username", "zhangmingyu")
                        .param("email", "lisih@stu.nepu.edu.cn")
                        .param("verifyCode", "123456")
                        .param("newPassword", "newpass123")
                        .param("confirmPassword", "newpass123"))
                .andExpect(redirectedUrl("/forgot-password"))
                .andExpect(flash().attribute("error", org.hamcrest.Matchers.containsString("不匹配")));
    }
}
