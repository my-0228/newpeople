package com.freshman.it;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestTemplate;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 忘记密码（**单步表单 + 邮箱验证码**）的真实 HTTP 端到端验证。
 *
 * 这是本功能最重要的一条测试：它同时证明了四件事，缺任何一件功能都不可用：
 *  ① 打开页面 → 用户名/邮箱/新密码/确认密码/验证码 **五个字段同时存在**（单步布局）
 *  ② 点"获取验证码" → 程序**真的把邮件发出去了**（由本地假 SMTP 捕获，不外发、不依赖网络）
 *  ③ 用**错误验证码**提交 → 密码必须原封不动（验证码校验真的在拦）
 *  ④ 用**邮件里的正确验证码**提交 → 密码被改，且能用**新密码真的登录成功**
 *
 * 为什么必须在 it 层用真实 HTTP：
 *  单元测试把 Service/Controller 都 mock 掉了，"验证码发得出去、改完密码能登录"
 *  这条完整链路只有走真实 Spring Security 过滤链 + 真实 SMTP 协议才能证明。
 *
 * 用随机端口启动，不影响开发者本机正在运行的实例。
 */
@Tag("it")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PasswordResetMailIT {

    /** 假 SMTP：整个类共用一个实例，端口在 Spring 启动前就要能拿到 */
    private static FakeSmtpServer smtp;

    @BeforeAll
    static void startSmtp() throws Exception {
        smtp = new FakeSmtpServer();
    }

    @AfterAll
    static void stopSmtp() {
        if (smtp != null) {
            smtp.close();
        }
    }

    /**
     * 把邮件配置指向假 SMTP。
     * 必须在上下文启动前通过 DynamicPropertySource 注入（@BeforeEach 太晚，那时 Bean 已创建）。
     */
    @DynamicPropertySource
    static void mailProps(DynamicPropertyRegistry registry) {
        // 确保假 SMTP 已启动（@BeforeAll 早于 property source 求值不确定，这里兜底）
        if (smtp == null) {
            try {
                smtp = new FakeSmtpServer();
            } catch (Exception e) {
                throw new IllegalStateException("无法启动假 SMTP", e);
            }
        }
        registry.add("app.mail.enabled", () -> "true");
        registry.add("app.mail.host", () -> "127.0.0.1");
        registry.add("app.mail.port", () -> smtp.port());
        registry.add("app.mail.ssl-enabled", () -> "false");
        registry.add("app.mail.username", () -> "sender@qq.com");
        registry.add("app.mail.password", () -> "dummy-auth-code");
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PasswordEncoder encoder;

    private long userId = -1;
    private String username;

    @AfterEach
    void cleanup() {
        if (userId > 0) {
            jdbc.update("DELETE FROM sys_user_role WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM sys_user WHERE id = ?", userId);
            System.out.println("[PasswordResetMailIT] 已清理测试用户 id=" + userId);
        }
    }

    @Test
    void singleStepFlowSendsCodeAndOnlyCorrectCodeCanResetPassword() throws Exception {
        username = "itmail" + UUID.randomUUID().toString().substring(0, 8);
        String email = username + "@stu.nepu.edu.cn";
        String oldPwd = "oldpass123";
        String newPwd = "newpass456";

        // ---------- 准备：真实用户 + 角色 ----------
        jdbc.update("INSERT INTO sys_user (username, password, real_name, email, status, deleted, create_time) "
                + "VALUES (?,?,?,?,1,0,NOW())", username, encoder.encode(oldPwd), "IT验证码", email);
        userId = jdbc.queryForObject("SELECT id FROM sys_user WHERE username = ?", Long.class, username);
        jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, 2)", userId);

        assertTrue(canLogin(username, oldPwd), "准备阶段：旧密码应能登录");

        // ---------- ① 页面：单步表单五个字段齐全 ----------
        String html = rest.getForObject("/forgot-password", String.class);
        assertNotNull(html);
        for (String field : new String[]{"name=\"username\"", "name=\"email\"",
                "name=\"newPassword\"", "name=\"confirmPassword\"", "name=\"verifyCode\""}) {
            assertTrue(html.contains(field), "单步表单应包含字段 " + field);
        }
        assertTrue(html.contains("获取验证码"), "应有『获取验证码』按钮");
        System.out.println("[PasswordResetMailIT] 页面五个字段齐全 ✓");

        // ---------- ② 获取验证码：邮件必须真的发出去 ----------
        int before = smtp.count();
        ResponseEntity<Map> sent = postSendCode(username, email);
        assertEquals(HttpStatus.OK, sent.getStatusCode());
        assertNotNull(sent.getBody());
        assertEquals(Boolean.TRUE, sent.getBody().get("success"),
                "获取验证码应成功：" + sent.getBody().get("message"));

        assertTrue(smtp.awaitMessages(before + 1, 5000), "假 SMTP 应收到验证码邮件");
        String code = smtp.lastCode();
        assertNotNull(code, "邮件里应能提取到 6 位验证码");
        assertEquals(email, smtp.recipients().get(smtp.count() - 1), "收件人应是库中登记的邮箱");
        System.out.println("[PasswordResetMailIT] 验证码邮件已捕获，验证码=" + code
                + "，收件人=" + email);

        // ---------- ③ 错误验证码：密码必须原封不动 ----------
        String hashBefore = currentHash();
        ResponseEntity<String> wrong = postReset(username, email, "000000".equals(code) ? "111111" : "000000",
                newPwd, newPwd);
        assertEquals(HttpStatus.FOUND, wrong.getStatusCode());
        assertTrue(String.valueOf(wrong.getHeaders().getLocation()).contains("/forgot-password"),
                "验证码错误应回到忘记密码页，实际：" + wrong.getHeaders().getLocation());
        assertEquals(hashBefore, currentHash(), "★ 验证码错误时密码必须原封不动");
        assertTrue(canLogin(username, oldPwd), "验证码错误后旧密码仍应有效");
        System.out.println("[PasswordResetMailIT] 错误验证码被正确拒绝，密码未变 ✓");

        // ---------- ④ 正确验证码：改密成功 + 新密码能登录 ----------
        ResponseEntity<String> ok = postReset(username, email, code, newPwd, newPwd);
        assertEquals(HttpStatus.FOUND, ok.getStatusCode());
        assertTrue(String.valueOf(ok.getHeaders().getLocation()).endsWith("/login"),
                "成功应重定向到登录页，实际：" + ok.getHeaders().getLocation());

        String hashAfter = currentHash();
        assertTrue(hashAfter.startsWith("$2"), "应为 BCrypt： " + hashAfter);
        assertTrue(encoder.matches(newPwd, hashAfter), "库中哈希应匹配新密码");

        assertTrue(canLogin(username, newPwd), "★ 用新密码必须能真的登录（本次需求的核心）");
        assertFalse(canLogin(username, oldPwd), "旧密码应已失效");
        System.out.println("[PasswordResetMailIT] 正确验证码改密成功，新密码可登录、旧密码失效 ✓");

        // ---------- 其它字段没被覆写 ----------
        var row = jdbc.queryForMap(
                "SELECT username, real_name, email, status, deleted FROM sys_user WHERE id = ?", userId);
        assertEquals(username, row.get("username"));
        assertEquals("IT验证码", row.get("real_name"));
        assertEquals(email, row.get("email"));
        assertEquals(1, ((Number) row.get("status")).intValue());
        assertEquals(0, ((Number) row.get("deleted")).intValue());

        // ---------- ⑤ 验证码一次性：同一个码不能再用一次 ----------
        String hashAfterUse = currentHash();
        postReset(username, email, code, "another789", "another789");
        assertEquals(hashAfterUse, currentHash(),
                "★ 验证码已被消费，再用同一个码不能改密");
        System.out.println("[PasswordResetMailIT] 验证码一次性校验通过 ✓");
    }

    /** 邮箱与库中不一致时，即使验证码正确也不能改密 */
    @Test
    void wrongEmailCannotResetEvenWithValidCode() throws Exception {
        username = "itmail" + UUID.randomUUID().toString().substring(0, 8);
        String email = username + "@stu.nepu.edu.cn";

        jdbc.update("INSERT INTO sys_user (username, password, real_name, email, status, deleted, create_time) "
                + "VALUES (?,?,?,?,1,0,NOW())", username, encoder.encode("oldpass123"), "IT验证码2", email);
        userId = jdbc.queryForObject("SELECT id FROM sys_user WHERE username = ?", Long.class, username);
        jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, 2)", userId);

        // 用正确的用户名 + 错误的邮箱去要验证码 → 必须被拒绝，且**不发信**
        int before = smtp.count();
        ResponseEntity<Map> rejected = postSendCode(username, "someoneelse@qq.com");
        assertEquals(HttpStatus.OK, rejected.getStatusCode());
        assertEquals(Boolean.FALSE, rejected.getBody().get("success"),
                "邮箱不匹配时应拒绝：" + rejected.getBody().get("message"));
        Thread.sleep(500);
        assertEquals(before, smtp.count(), "★ 身份核实不通过时绝不能发信");

        String hashBefore = currentHash();
        postReset(username, "someoneelse@qq.com", "123456", "hacked123", "hacked123");
        assertEquals(hashBefore, currentHash(), "邮箱不匹配时密码必须原封不动");
    }

    // ==================== 辅助 ====================

    /** 获取验证码（JSON 接口，不跟随重定向） */
    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> postSendCode(String u, String e) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", u);
        form.add("email", e);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        return rest.postForEntity("/forgot-password/send-code", new HttpEntity<>(form, headers), Map.class);
    }

    /** 提交重置（不跟随重定向，靠 Location 判断成败） */
    private ResponseEntity<String> postReset(String u, String e, String code, String pwd, String confirm) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", u);
        form.add("email", e);
        form.add("verifyCode", code);
        form.add("newPassword", pwd);
        form.add("confirmPassword", confirm);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        return rest.postForEntity("/forgot-password", new HttpEntity<>(form, headers), String.class);
    }

    private String currentHash() {
        return jdbc.queryForObject("SELECT password FROM sys_user WHERE id = ?", String.class, userId);
    }

    /** 打真实登录端点判断能否登录 */
    private boolean canLogin(String u, String pwd) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", u);
        form.add("password", pwd);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

        RestTemplate client = new RestTemplate();
        client.setRequestFactory(new org.springframework.http.client.SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(java.net.HttpURLConnection connection, String httpMethod)
                    throws java.io.IOException {
                super.prepareConnection(connection, httpMethod);
                connection.setInstanceFollowRedirects(false);
            }
        });

        ResponseEntity<String> resp = client.postForEntity(
                rest.getRootUri() + "/login", new HttpEntity<>(form, headers), String.class);
        String location = String.valueOf(resp.getHeaders().getLocation());
        boolean success = resp.getStatusCode() == HttpStatus.FOUND && !location.contains("error");
        System.out.println("[PasswordResetMailIT] 登录 " + u + " → HTTP " + resp.getStatusCode()
                + " " + location + " ⇒ " + (success ? "成功" : "失败"));
        return success;
    }
}
