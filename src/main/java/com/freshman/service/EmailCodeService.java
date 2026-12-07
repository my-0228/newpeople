package com.freshman.service;

import com.freshman.config.MailProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import jakarta.mail.internet.MimeMessage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 邮箱验证码服务：生成 → 发送 → 校验，全流程收口在这里。
 *
 * 安全设计（逐条都是必要的，不是装饰）：
 *  ① 验证码 6 位数字，用 SecureRandom 生成（不用 Math.random —— 可预测）；
 *  ② **不存明文**：内存里只存 SHA-256(验证码 + 服务端盐)，即使内存被 dump 也拿不到验证码；
 *  ③ 一次性：校验成功后立刻删除，不能复用；
 *  ④ 有效期默认 5 分钟，过期即作废；
 *  ⑤ 发送频率限制：同一账号 60 秒内只能发一次、每小时最多 5 次
 *     —— 防止有人拿你的邮箱当邮件轰炸机，把 QQ 邮箱的发信额度打爆；
 *  ⑥ 校验失败次数上限（默认 5 次）：超过即作废，必须重新发送
 *     —— 否则 6 位验证码可以被暴力穷举；
 *  ⑦ 验证码只发往**数据库里登记的邮箱**，绝不用前端传来的地址
 *     —— 否则攻击者可以把验证码发到自己的邮箱。
 *
 * 存储：进程内 ConcurrentHashMap，到期惰性清理。
 *  局限：多实例部署时验证码不共享，需换成 Redis。单体应用足够。
 *
 * 所属模块：系统管理 / 用户模块
 * @author AI Module Team
 * @version 1.0
 */
@Service
public class EmailCodeService {

    private static final Logger log = LoggerFactory.getLogger(EmailCodeService.class);

    private static final SecureRandom RANDOM = new SecureRandom();

    /** 服务端盐：让内存中的哈希无法被离线彩虹表反查（验证码只有 6 位，空间仅 100 万） */
    private static final String HASH_SALT = "freshman-orientation::email-code::v1";

    private final MailProperties props;

    /** 惰性初始化的 JavaMailSender：未启用邮件时不建立任何 SMTP 连接 */
    private volatile JavaMailSender mailSender;

    /**
     * 验证码记录。key = 规范化后的邮箱。
     *
     * 以邮箱为 key（而不是用户名）：验证码的归属本质是"谁能收到这封邮件"，
     * 且调用方在发送前已校验过"用户名与邮箱属于同一账号"。
     */
    private static final Map<String, CodeRecord> CODES = new ConcurrentHashMap<>();

    /** 发送频率记录：key = 邮箱 */
    private static final Map<String, SendWindow> SEND_WINDOWS = new ConcurrentHashMap<>();

    public EmailCodeService(MailProperties props) {
        this.props = props;
    }

    // ==================== 内部结构 ====================

    private static final class CodeRecord {
        String hash;            // SHA-256(验证码 + 盐)
        long expireAt;          // 过期时间戳
        int failedAttempts;     // 已失败次数
        long issuedAt;          // 签发时间（用于重发间隔判定）
    }

    private static final class SendWindow {
        long windowStart;       // 本小时窗口起点
        int sentInWindow;       // 本小时已发次数
    }

    /** 发送结果 */
    public record SendResult(boolean success, String message) {
        public static SendResult ok(String message) { return new SendResult(true, message); }
        public static SendResult fail(String message) { return new SendResult(false, message); }
    }

    /** 校验结果 */
    public enum VerifyOutcome {
        /** 校验通过（验证码已消费） */
        OK,
        /** 没有有效的验证码（未发送 / 已过期 / 已被用完） */
        NO_CODE,
        /** 验证码错误 */
        MISMATCH,
        /** 失败次数超限，验证码已作废 */
        TOO_MANY_ATTEMPTS
    }

    public record VerifyResult(VerifyOutcome outcome, String message) {
        public boolean isOk() { return outcome == VerifyOutcome.OK; }
    }

    // ==================== 发送 ====================

    /**
     * 生成并发送验证码到指定邮箱。
     *
     * @param email 收件地址。**必须由调用方从数据库取出**，不能直接用前端传值
     * @return 发送结果（消息可直接展示给用户）
     */
    public SendResult sendCode(String email) {
        if (email == null || email.isBlank()) {
            return SendResult.fail("账号未登记邮箱，无法发送验证码，请联系管理员");
        }
        String key = email.trim().toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();

        // ---------- 频率限制 ----------
        String rateError = checkRateLimit(key, now);
        if (rateError != null) {
            return SendResult.fail(rateError);
        }

        // ---------- 发送前的配置自检：不满足就明确报错，而不是发出去一半 ----------
        if (mailSender() == null) {
            return SendResult.fail("系统未配置邮件服务，暂时无法发送验证码，请联系管理员");
        }

        // ---------- 生成验证码 ----------
        String code = String.format("%06d", RANDOM.nextInt(1_000_000));

        CodeRecord rec = new CodeRecord();
        rec.hash = sha256(code);
        rec.expireAt = now + props.getCodeExpireMinutes() * 60_000L;
        rec.failedAttempts = 0;
        rec.issuedAt = now;

        // ---------- 真正发信 ----------
        try {
            send(email.trim(), code);
        } catch (Exception e) {
            // 发信失败必须**不写入记录**，否则用户拿不到验证码却被告知"已发送"
            log.warn("[邮箱验证码] 发送失败（收件人已脱敏）：{}", maskEmail(key));
            log.debug("[邮箱验证码] 发送异常详情", e);
            return SendResult.fail("验证码发送失败，请稍后重试或联系管理员");
        }

        // 发送成功才记账
        CODES.put(key, rec);
        markSent(key, now);

        log.info("[邮箱验证码] 已向 {} 发送验证码，有效期 {} 分钟",
                maskEmail(key), props.getCodeExpireMinutes());
        return SendResult.ok(String.format(
                "验证码已发送至 %s，%d 分钟内有效", maskEmail(key), props.getCodeExpireMinutes()));
    }

    // ==================== 校验 ====================

    /**
     * 校验验证码。**校验成功即消费掉该验证码**（一次性）。
     */
    public VerifyResult verify(String email, String inputCode) {
        if (email == null || email.isBlank()) {
            return new VerifyResult(VerifyOutcome.NO_CODE, "请先获取验证码");
        }
        if (inputCode == null || inputCode.isBlank()) {
            return new VerifyResult(VerifyOutcome.MISMATCH, "请输入邮箱验证码");
        }
        String key = email.trim().toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();

        CodeRecord rec = CODES.get(key);
        if (rec == null) {
            return new VerifyResult(VerifyOutcome.NO_CODE, "验证码不存在或已失效，请重新获取");
        }

        synchronized (rec) {
            if (now > rec.expireAt) {
                CODES.remove(key);
                return new VerifyResult(VerifyOutcome.NO_CODE, "验证码已过期，请重新获取");
            }
            if (rec.failedAttempts >= props.getCodeMaxVerifyAttempts()) {
                CODES.remove(key);
                return new VerifyResult(VerifyOutcome.TOO_MANY_ATTEMPTS, "验证码错误次数过多，请重新获取");
            }
            if (!sha256(inputCode.trim()).equals(rec.hash)) {
                rec.failedAttempts++;
                int left = props.getCodeMaxVerifyAttempts() - rec.failedAttempts;
                if (left <= 0) {
                    CODES.remove(key);
                    return new VerifyResult(VerifyOutcome.TOO_MANY_ATTEMPTS,
                            "验证码错误次数过多，请重新获取");
                }
                return new VerifyResult(VerifyOutcome.MISMATCH,
                        "验证码错误，还可尝试 " + left + " 次");
            }
            // 通过：消费掉（一次性）
            CODES.remove(key);
            return new VerifyResult(VerifyOutcome.OK, "验证码校验通过");
        }
    }

    // ==================== 内部工具 ====================

    /** 返回 null 表示允许发送；否则返回拒绝原因 */
    private String checkRateLimit(String key, long now) {
        CodeRecord existing = CODES.get(key);
        if (existing != null && now - existing.issuedAt < props.getCodeResendIntervalSeconds() * 1000L) {
            long wait = (props.getCodeResendIntervalSeconds() * 1000L - (now - existing.issuedAt)) / 1000L;
            return "发送过于频繁，请 " + Math.max(1, wait) + " 秒后再试";
        }
        SendWindow w = SEND_WINDOWS.computeIfAbsent(key, k -> {
            SendWindow nw = new SendWindow();
            nw.windowStart = now;
            return nw;
        });
        synchronized (w) {
            if (now - w.windowStart > 3600_000L) {   // 超过 1 小时，重开窗口
                w.windowStart = now;
                w.sentInWindow = 0;
            }
            if (w.sentInWindow >= props.getCodeMaxPerHour()) {
                return "该邮箱今日获取验证码次数过多，请 1 小时后再试";
            }
        }
        return null;
    }

    private void markSent(String key, long now) {
        SendWindow w = SEND_WINDOWS.get(key);
        if (w != null) {
            synchronized (w) {
                w.sentInWindow++;
            }
        }
    }

    /** 验证码正文：**不含用户名**，避免邮箱被他人看到后连带泄露账号 */
    private void send(String to, String code) throws Exception {
        JavaMailSender sender = mailSender();
        MimeMessage msg = sender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(msg, false, StandardCharsets.UTF_8.name());
        helper.setFrom(props.getUsername(), props.getFromName());
        helper.setTo(to);
        helper.setSubject("【智慧迎新系统】密码重置验证码");
        helper.setText(buildBody(code), false);
        sender.send(msg);
    }

    private String buildBody(String code) {
        return "您正在重置智慧迎新系统的账号密码。\n\n"
                + "验证码：" + code + "\n\n"
                + "该验证码 " + props.getCodeExpireMinutes() + " 分钟内有效，且只能使用一次。\n"
                + "如果这不是您本人的操作，请忽略本邮件，您的密码不会发生变化。\n\n"
                + "—— 智慧迎新系统";
    }

    /**
     * 惰性创建 JavaMailSender。
     *
     * 不用 @Bean 注入的原因：邮件未启用（app.mail.enabled=false）时，
     * Spring Boot 的 MailSenderAutoConfiguration 仍会创建 JavaMailSender，
     * 而缺 username/password 会导致启动期就报错。这里改为"真正要发信时才创建"，
     * 并在配置不全时返回 null，由调用方给出面向用户的明确提示。
     */
    private JavaMailSender mailSender() {
        if (!props.isEnabled()) {
            return null;
        }
        if (props.getUsername() == null || props.getUsername().isBlank()
                || props.getPassword() == null || props.getPassword().isBlank()) {
            log.warn("[邮箱验证码] app.mail.enabled=true 但未配置 username/password，无法发信。"
                    + "请设置环境变量 APP_MAIL_USERNAME / APP_MAIL_PASSWORD");
            return null;
        }
        JavaMailSender local = mailSender;
        if (local == null) {
            synchronized (this) {
                local = mailSender;
                if (local == null) {
                    JavaMailSenderImpl impl = new JavaMailSenderImpl();
                    impl.setHost(props.getHost());
                    impl.setPort(props.getPort());
                    impl.setUsername(props.getUsername());
                    impl.setPassword(props.getPassword());
                    impl.setDefaultEncoding(StandardCharsets.UTF_8.name());

                    Properties p = impl.getJavaMailProperties();
                    p.put("mail.transport.protocol", "smtp");
                    p.put("mail.smtp.auth", "true");
                    p.put("mail.smtp.ssl.enable", String.valueOf(props.isSslEnabled()));
                    p.put("mail.smtp.connectiontimeout", String.valueOf(props.getTimeoutMs()));
                    p.put("mail.smtp.timeout", String.valueOf(props.getTimeoutMs()));
                    p.put("mail.smtp.writetimeout", String.valueOf(props.getTimeoutMs()));
                    impl.setJavaMailProperties(p);

                    local = impl;
                    mailSender = local;
                }
            }
        }
        return local;
    }

    /** 邮箱脱敏：日志里不留明文邮箱（保留首字符与域名，仍可区分不同收件人） */
    static String maskEmail(String email) {
        if (email == null) {
            return "";
        }
        int at = email.indexOf('@');
        if (at <= 1) {
            return "***" + (at < 0 ? "" : email.substring(at));
        }
        return email.charAt(0) + "***" + email.substring(at);
    }

    static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest((HASH_SALT + text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 测试/运维用：清空所有验证码与限流记录 */
    public void clearAll() {
        CODES.clear();
        SEND_WINDOWS.clear();
    }

    /** 当前待校验的验证码数量（供测试断言"过期已清理"） */
    public int pendingCount() {
        return CODES.size();
    }
}
