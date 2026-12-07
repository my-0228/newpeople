package com.freshman.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 邮件发送配置（前缀 app.mail）
 *
 * 安全约定（重要）：
 *  本类**不提供任何默认密码**。授权码只能通过环境变量注入，
 *  因为 application.yml 在 git 跟踪中，明文写密码会永久留在仓库历史里
 *  （本项目已因此在 Embedding Key / LLM Key 上踩过坑）。
 *
 * 为什么 QQ 邮箱必须用"授权码"而不是 QQ 密码：
 *  腾讯自 2022 年起关闭了第三方客户端的密码登录 SMTP，必须使用
 *  邮箱设置中生成的 16 位授权码（免费、可随时吊销）。填 QQ 密码会认证失败。
 *
 * 所属模块：系统管理 / 用户模块
 * @author AI Module Team
 * @version 1.0
 */
@Data
@Component
@ConfigurationProperties(prefix = "app.mail")
public class MailProperties {

    /**
     * 邮件功能总开关。
     *
     * false：忘记密码退回"用户名 + 邮箱一致性校验"（无验证码），便于本地开发；
     * true ：必须通过邮箱验证码才能重置密码（生产应设为 true）。
     *
     * 默认 false 是**安全默认值**：宁可少一层验证码，也不能在没配 SMTP 的环境里
     * 让"验证码校验"因为发不出信而静默失败。
     */
    private boolean enabled = false;

    /** SMTP 服务器地址，QQ 邮箱为 smtp.qq.com */
    private String host = "smtp.qq.com";

    /** SMTP 端口：465=SSL（推荐），587=STARTTLS */
    private int port = 465;

    /** 发信账号（你的 QQ 邮箱地址） */
    private String username;

    /**
     * SMTP 授权码。
     * **绝不要在此处写默认值** —— 只能由环境变量 APP_MAIL_PASSWORD 注入。
     */
    private String password;

    /** 发件人显示名 */
    private String fromName = "智慧迎新系统";

    /** 验证码有效期（分钟） */
    private int codeExpireMinutes = 5;

    /** 同一账号两次发送的最小间隔（秒） */
    private int codeResendIntervalSeconds = 60;

    /** 同一账号每小时最多发送次数（防止被当成邮件轰炸机，打爆发信额度） */
    private int codeMaxPerHour = 5;

    /** 单个验证码最多允许校验失败的次数，超过即作废重发 */
    private int codeMaxVerifyAttempts = 5;

    /** 是否启用 SSL（465 端口用 true；587 端口 STARTTLS 用 false） */
    private boolean sslEnabled = true;

    /** 连接/读写超时（毫秒） */
    private int timeoutMs = 10000;
}
