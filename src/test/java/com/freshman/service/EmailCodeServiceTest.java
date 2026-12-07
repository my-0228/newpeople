package com.freshman.service;

import com.freshman.config.MailProperties;
import com.freshman.it.FakeSmtpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * EmailCodeService 的单元测试 —— 用**本地假 SMTP 服务器**捕获程序真实发出的邮件。
 *
 * 为什么不用 mock 掉发送：
 *  如果 mock 掉发信，就测不出"邮件正文里到底有没有验证码""发给的是不是正确收件人"
 *  —— 而这两点恰恰是功能能否被用户用起来的关键。假 SMTP 让程序真的走一遍
 *  SMTP 协议（EHLO/AUTH/MAIL FROM/RCPT TO/DATA），我们再把邮件读出来断言。
 *
 * 覆盖重点（每条错了都会造成真实安全问题或功能不可用）：
 *  ① 验证码真的发出去了，收件人是传入的地址，正文里带着 6 位验证码
 *  ② 验证码**不存明文**（内存中只有哈希）
 *  ③ 校验正确 → 通过；且**一次性**（同一验证码不能用第二次）
 *  ④ 过期即失效
 *  ⑤ 连错达上限即作废
 *  ⑥ 发送频率限制（60 秒内不能重发、每小时上限）
 *  ⑦ 邮件正文**不含用户名**（避免邮箱被他人看到后连带泄露账号）
 */
class EmailCodeServiceTest {

    private FakeSmtpServer smtp;
    private MailProperties props;
    private EmailCodeService service;

    @BeforeEach
    void setUp() throws Exception {
        smtp = new FakeSmtpServer();
        props = new MailProperties();
        props.setEnabled(true);
        props.setHost("127.0.0.1");
        props.setPort(smtp.port());
        props.setSslEnabled(false);
        props.setUsername("sender@qq.com");
        props.setPassword("dummy-auth-code");
        props.setCodeExpireMinutes(5);
        props.setCodeResendIntervalSeconds(60);
        props.setCodeMaxPerHour(5);
        props.setCodeMaxVerifyAttempts(5);

        service = new EmailCodeService(props);
        // 注入指向假 SMTP 的 sender（生产代码里是惰性自建，测试里直接注入以省去网络细节）
        ReflectionTestUtils.setField(service, "mailSender", smtp.mailSender(props.getUsername(), props.getPassword()));
        // 清空静态验证码/限流记录：它们是**跨测试类共享**的静态状态，
        // 不清会让上一个用例的记录影响下一个（表现为莫名限流或验证码不匹配）
        service.clearAll();
    }

    @AfterEach
    void tearDown() {
        if (smtp != null) {
            smtp.close();
        }
    }

    private String uniqueEmail() {
        return "u" + java.util.UUID.randomUUID().toString().substring(0, 8) + "@stu.nepu.edu.cn";
    }

    // ==================== ① 发送 ====================

    @Test
    @DisplayName("★ 发送验证码：邮件真的发出，收件人正确，正文含 6 位验证码")
    void sendCodeDeliversMailWithSixDigitCode() throws Exception {
        String to = uniqueEmail();

        EmailCodeService.SendResult r = service.sendCode(to);

        assertTrue(r.success(), "应发送成功：" + r.message());
        assertTrue(smtp.awaitMessages(1, 5000), "假 SMTP 应收到 1 封邮件");
        assertEquals(1, smtp.count());
        assertEquals(List.of(to), smtp.recipients(), "收件人必须是传入的地址");

        String body = smtp.bodies().get(0);
        String code = smtp.lastCode();
        assertNotNull(code, "邮件正文应含『验证码：xxxxxx』，实际正文：\n" + body);
        assertTrue(code.matches("\\d{6}"), "验证码必须是 6 位数字： " + code);
        // 主题含中文，JavaMail 会做 MIME 编码 —— 这里断言的是**解码后**的主题
        assertTrue(String.valueOf(smtp.subjects().get(0)).contains("智慧迎新系统"),
                "主题应带系统名，实际：" + smtp.subjects());
        assertTrue(body.contains("智慧迎新系统"), "正文应带系统名，实际正文：\n" + body);

        // 提示信息里必须做邮箱脱敏（不能把完整邮箱回显到页面/日志）
        assertFalse(r.message().contains(to), "提示语不应回显完整邮箱：" + r.message());
    }

    @Test
    @DisplayName("邮件正文**不含用户名**（邮箱被他人看到时不连带泄露账号）")
    void mailBodyDoesNotLeakUsername() throws Exception {
        String to = uniqueEmail();
        service.sendCode(to);
        smtp.awaitMessages(1, 5000);

        String body = smtp.bodies().get(0);
        assertFalse(body.contains("zhangmingyu"), "正文不应包含任何用户名");
        // 收件邮箱只出现在 MIME 头（To:）里，正文中不应出现 —— 邮件本身当然知道发给谁
        assertFalse(body.contains(to), "正文不应包含完整收件邮箱，实际正文：\n" + body);
    }

    @Test
    @DisplayName("★ 验证码不以明文存在内存里（只存 SHA-256 哈希）")
    void codeIsNotStoredInPlainText() throws Exception {
        String to = uniqueEmail();
        service.sendCode(to);
        smtp.awaitMessages(1, 5000);
        String realCode = smtp.lastCode();
        assertNotNull(realCode);

        // 通过反射读出内部记录，确认里面没有明文验证码
        var f = EmailCodeService.class.getDeclaredField("CODES");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        var map = (java.util.Map<String, Object>) f.get(null);
        Object rec = map.get(to.toLowerCase());
        assertNotNull(rec, "应有一条验证码记录");

        String dump = rec.toString();
        Object hashField = rec.getClass().getDeclaredField("hash");
        ((java.lang.reflect.Field) hashField).setAccessible(true);
        String storedHash = String.valueOf(((java.lang.reflect.Field) hashField).get(rec));

        assertNotEquals(realCode, storedHash, "存的不能是明文验证码");
        assertFalse(storedHash.contains(realCode), "哈希里不应包含明文验证码");
        assertEquals(64, storedHash.length(), "应是 SHA-256 十六进制（64 字符）");
        assertEquals(EmailCodeService.sha256(realCode), storedHash, "哈希应等于 sha256(验证码)");
    }

    // ==================== ③ 校验与一次性 ====================

    @Test
    @DisplayName("★ 验证码正确 → 通过；且**一次性**，再用同一个码必须失败")
    void correctCodePassesOnceOnly() throws Exception {
        String to = uniqueEmail();
        service.sendCode(to);
        smtp.awaitMessages(1, 5000);
        String code = smtp.lastCode();

        var first = service.verify(to, code);
        assertTrue(first.isOk(), "第一次校验应通过：" + first.message());

        var second = service.verify(to, code);
        assertFalse(second.isOk(), "同一验证码不能复用");
        assertEquals(EmailCodeService.VerifyOutcome.NO_CODE, second.outcome());
    }

    @Test
    @DisplayName("验证码错误 → MISMATCH，并提示剩余次数；错满上限后作废")
    void wrongCodeReportsRemainingAttemptsThenInvalidates() throws Exception {
        String to = uniqueEmail();
        service.sendCode(to);
        smtp.awaitMessages(1, 5000);
        String real = smtp.lastCode();
        String wrong = real.equals("000000") ? "111111" : "000000";

        for (int i = 1; i <= 4; i++) {
            var r = service.verify(to, wrong);
            assertEquals(EmailCodeService.VerifyOutcome.MISMATCH, r.outcome(), "第 " + i + " 次应为 MISMATCH");
            assertTrue(r.message().contains("还可尝试"),
                    "应提示剩余次数，实际：" + r.message());
        }
        // 第 5 次错误 → 达到上限，作废
        var last = service.verify(to, wrong);
        assertEquals(EmailCodeService.VerifyOutcome.TOO_MANY_ATTEMPTS, last.outcome());

        // 作废后即使拿正确验证码也不行
        var afterInvalid = service.verify(to, real);
        assertEquals(EmailCodeService.VerifyOutcome.NO_CODE, afterInvalid.outcome(),
                "验证码作废后即使输入正确也应失败");
    }

    @Test
    @DisplayName("未发送就校验 → NO_CODE；空验证码 → MISMATCH（不算失败次数）")
    void verifyWithoutSendingBehavesCorrectly() {
        String to = uniqueEmail();
        assertEquals(EmailCodeService.VerifyOutcome.NO_CODE, service.verify(to, "123456").outcome());

        // 先发一个，再试空输入：空输入应提示输入，而不是消耗失败次数
        service.sendCode(to);
        var blank = service.verify(to, "   ");
        assertEquals(EmailCodeService.VerifyOutcome.MISMATCH, blank.outcome());
        assertTrue(blank.message().contains("请输入"), blank.message());
    }

    // ==================== ④ 过期 ====================

    @Test
    @DisplayName("★ 验证码过期即失效")
    void expiredCodeIsRejected() throws Exception {
        String to = uniqueEmail();
        service.sendCode(to);
        smtp.awaitMessages(1, 5000);
        String code = smtp.lastCode();

        // 把有效期改成 0 分钟并把签发时间往前推，模拟过期（不依赖真实等待）
        var f = EmailCodeService.class.getDeclaredField("CODES");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        var map = (java.util.Map<String, Object>) f.get(null);
        Object rec = map.get(to.toLowerCase());
        var expireField = rec.getClass().getDeclaredField("expireAt");
        expireField.setAccessible(true);
        expireField.setLong(rec, System.currentTimeMillis() - 1000);   // 已过期

        var r = service.verify(to, code);
        assertEquals(EmailCodeService.VerifyOutcome.NO_CODE, r.outcome(), "过期应失效");
        assertTrue(r.message().contains("过期") || r.message().contains("重新获取"), r.message());
    }

    // ==================== ⑥ 发送频率限制 ====================

    @Test
    @DisplayName("★ 60 秒内不能重复发送（防止被当作邮件轰炸机）")
    void resendWithinIntervalIsRejected() throws Exception {
        String to = uniqueEmail();

        assertTrue(service.sendCode(to).success());
        smtp.awaitMessages(1, 5000);

        EmailCodeService.SendResult again = service.sendCode(to);
        assertFalse(again.success(), "间隔内重发应被拒绝");
        assertTrue(again.message().contains("频繁"), again.message());
        assertEquals(1, smtp.count(), "被拒绝时不应真的再发一封邮件");
    }

    @Test
    @DisplayName("★ 每小时发送次数上限：达到上限后拒绝（即使已过重发间隔）")
    void hourlyLimitIsEnforced() throws Exception {
        String to = uniqueEmail();

        // 上限 5 次：逐次发送，每次先把重发间隔"骗过"（把签发时间往前推）
        for (int i = 0; i < 5; i++) {
            var r = service.sendCode(to);
            assertTrue(r.success(), "第 " + (i + 1) + " 次应成功：" + r.message());
            forceResendAllowed(to);
        }
        smtp.awaitMessages(5, 8000);

        EmailCodeService.SendResult sixth = service.sendCode(to);
        assertFalse(sixth.success(), "超过每小时上限应被拒绝");
        assertTrue(sixth.message().contains("1 小时") || sixth.message().contains("次数过多"),
                sixth.message());
    }

    /** 把签发时间往前推，绕过"60 秒重发间隔"，以便单独验证每小时上限 */
    private void forceResendAllowed(String email) throws Exception {
        var f = EmailCodeService.class.getDeclaredField("CODES");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        var map = (java.util.Map<String, Object>) f.get(null);
        Object rec = map.get(email.toLowerCase());
        if (rec == null) {
            return;
        }
        var issuedField = rec.getClass().getDeclaredField("issuedAt");
        issuedField.setAccessible(true);
        issuedField.setLong(rec, System.currentTimeMillis() - 120_000);   // 2 分钟前
    }

    @Test
    @DisplayName("限流按邮箱隔离：A 被限流不影响 B 发送")
    void rateLimitIsPerEmail() throws Exception {
        String a = uniqueEmail();
        String b = uniqueEmail();

        assertTrue(service.sendCode(a).success());
        assertFalse(service.sendCode(a).success(), "A 应被限流");
        assertTrue(service.sendCode(b).success(), "B 不应受影响");
    }

    // ==================== ⑦ 配置与边界 ====================

    @Test
    @DisplayName("邮件未启用 / 未配授权码 → 明确失败，且不发信")
    void disabledOrUnconfiguredMailFailsClearly() {
        props.setEnabled(false);
        EmailCodeService offService = new EmailCodeService(props);
        EmailCodeService.SendResult off = offService.sendCode(uniqueEmail());
        assertFalse(off.success());
        assertTrue(off.message().contains("未配置邮件服务"), off.message());

        props.setEnabled(true);
        props.setPassword("");      // 未配授权码
        EmailCodeService noPwd = new EmailCodeService(props);
        EmailCodeService.SendResult r = noPwd.sendCode(uniqueEmail());
        assertFalse(r.success(), "缺授权码时必须失败而不是假装成功");
        assertEquals(0, smtp.count(), "配置不全时不应发出任何邮件");
    }

    @Test
    @DisplayName("邮箱为空 → 拒绝发送")
    void blankEmailIsRejected() {
        assertFalse(service.sendCode(null).success());
        assertFalse(service.sendCode("   ").success());
    }

    @Test
    @DisplayName("邮箱脱敏：保留首字符与域名，日志里不留明文")
    void maskEmailKeepsShapeButHidesLocalPart() {
        assertEquals("z***@stu.nepu.edu.cn", EmailCodeService.maskEmail("zhangmy@stu.nepu.edu.cn"));
        assertEquals("***", EmailCodeService.maskEmail(""));
    }
}
