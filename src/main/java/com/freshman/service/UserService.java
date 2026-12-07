package com.freshman.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.freshman.entity.User;

/**
 * 用户服务接口
 * 功能：定义用户相关的业务逻辑接口，继承MyBatis-Plus的IService获得通用CRUD方法，
 *       并扩展了用户注册、用户名查询、登录时间更新等自定义业务方法
 * 负责成员：D (Team Lead)
 * 所属模块：系统管理 / 用户模块
 *
 * @author D (Team Lead)
 * @version 1.0
 */
public interface UserService extends IService<User> {

    /**
     * 用户注册
     * 功能：验证用户名唯一性，加密密码后保存用户信息到数据库
     *
     * @param user 待注册的用户实体（需包含用户名和密码）
     * @return true-注册成功 false-注册失败（如用户名已存在）
     */
    boolean register(User user);

    /**
     * 根据用户名查询用户
     * 功能：用于登录认证、用户信息展示等场景
     *
     * @param username 用户名（登录名）
     * @return 查询到的用户实体，如果用户不存在则返回null
     */
    User findByUsername(String username);

    /**
     * 更新用户最后登录时间
     * 功能：用户成功登录后，将其最后登录时间更新为当前时间
     *
     * @param userId 用户ID
     */
    void updateLastLoginTime(Long userId);

    /**
     * 按邮箱查询用户（忘记密码用）
     *
     * 注意：sys_user.email **没有唯一约束**（库中实测存在同一邮箱对应两个账号的情况），
     * 因此本方法返回**列表**而不是单个用户，由调用方判定"0 条 / 1 条 / 多条"三种情形。
     *
     * @param email 邮箱，为空或空白时返回空列表
     * @return 匹配的用户列表（最多返回 2 条即可判定歧义，但这里不限制上限以便排查）
     */
    java.util.List<User> findByEmail(String email);

    /**
     * 忘记密码：凭**用户名 + 邮箱**双重核实后重置密码
     *
     * 为什么要两个都对上（而不是只对邮箱）：
     *  1. 邮箱列无唯一约束，库中确实存在"同一邮箱对应两个账号"的数据（mayue / my 共用
     *     1771826962@qq.com）。只凭邮箱无法确定目标，多加用户名可消除歧义。
     *  2. 用户明确知道自己在改哪个账号，避免"改完密码却登不上"——
     *     表现是改了一个账号、却拿新密码去登另一个账号。
     *
     * 校验顺序（先便宜后昂贵）：
     *  1. 参数格式校验（用户名/邮箱/密码强度）；
     *  2. 限流检查（同一用户名短时间多次失败即拒绝，防暴力枚举）；
     *  3. 按用户名查账号；
     *  4. 校验该账号的邮箱与输入一致（忽略大小写与空格）；
     *  5. 账号被禁用 → 拒绝；
     *  6. 新密码不得与原密码相同；
     *  7. BCrypt 加密后落库。
     *
     * @param username    登录用户名，必须与邮箱属于同一个账号
     * @param email       注册邮箱
     * @param verifyCode  邮箱验证码。当 app.mail.enabled=true 时**必填**且校验失败即拒绝；
     *                    为 false 时忽略该参数（退化为"用户名+邮箱一致性"校验，便于本地开发）
     * @param newPassword 新密码（明文，方法内加密）
     * @param confirmPassword 确认密码，必须与 newPassword 一致
     * @return 重置结果，含结果码与**可直接展示给用户**的提示语
     */
    ResetResult resetPasswordByEmail(String username, String email, String verifyCode,
                                     String newPassword, String confirmPassword);

    /**
     * 忘记密码第 1 步：仅校验"用户名 + 邮箱属于同一账号"，**不改动任何数据**。
     *
     * 供"发送验证码"接口使用：只有身份核实通过，才允许把验证码发往该账号登记的邮箱。
     * 拆成独立方法而不是复用 resetPasswordByEmail，是因为本方法**无副作用**，
     * 单元测试可以直接断言"调用它绝不写库"。
     *
     * @return SUCCESS 表示身份核实通过；否则为失败原因（消息可直接展示）
     */
    ResetResult verifyIdentityForReset(String username, String email);

    /**
     * 忘记密码的处理结果。
     *
     * 用受控的结果码（而不是抛异常或返回 boolean）承载"为什么失败"，
     * 这样 Controller 只负责展示，业务判定全部收口在 Service，便于单元测试。
     *
     * @param outcome  结果码
     * @param message  面向用户的提示语（**已做信息收敛**，不泄露账号是否存在）
     * @param username 成功时的账号名，供跳转登录页后提示"哪个账号的密码被改了"
     */
    record ResetResult(Outcome outcome, String message, String username) {

        public enum Outcome {
            /** 重置成功 */
            SUCCESS,
            /** 参数不合法（邮箱格式 / 密码强度 / 两次不一致）—— 可提示具体原因 */
            INVALID_INPUT,
            /** 邮箱与账号信息不匹配（含"用户名不存在"、"邮箱对不上"、"账号被禁用"，刻意合并以免泄露账号存在性） */
            NOT_MATCHED,
            /** 仅用于兼容旧调用语义：邮箱或用户名对应多个账号（当前按用户名查，通常不会出现） */
            AMBIGUOUS,
            /** 触发限流 */
            RATE_LIMITED
        }

        public boolean isSuccess() {
            return outcome == Outcome.SUCCESS;
        }

        public static ResetResult success(String username, String message) {
            return new ResetResult(Outcome.SUCCESS, message, username);
        }

        public static ResetResult fail(Outcome outcome, String message) {
            return new ResetResult(outcome, message, null);
        }
    }
}
