package com.freshman.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 忘记密码 → 登录 的**真实 HTTP 端到端验证**（真实 MySQL + 真实 Spring Security 过滤链）。
 *
 * 为什么必须在 it 层做、且必须打真实 HTTP：
 *  单元测试把 Service 和 Controller 都 mock 掉了，无法证明
 *  "重置后的密码真的能通过 Spring Security 的登录校验" ——
 *  而"改完密码登不上"正是用户实际报出的问题。
 *  只有走完整过滤链（SecurityConfig → UserDetailsService → 查库 → BCrypt 比对）
 *  才能证明这条链路是通的。
 *
 * 用随机端口启动，**不影响**开发者本机正在运行的实例。
 */
@Tag("it")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PasswordResetLoginIT {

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
            System.out.println("[PasswordResetLoginIT] 已清理测试用户 id=" + userId);
        }
    }

    @Test
    void resetThenLoginSucceedsAndWrongCredentialsAreRejected() {
        username = "itreset" + UUID.randomUUID().toString().substring(0, 8);
        String email = username + "@stu.nepu.edu.cn";
        String oldPwd = "oldpass123";
        String newPwd = "newpass456";

        // ---------- 准备：造真实用户 + 角色关联（否则登录后没权限） ----------
        jdbc.update("INSERT INTO sys_user (username, password, real_name, email, status, deleted, create_time) "
                + "VALUES (?,?,?,?,1,0,NOW())", username, encoder.encode(oldPwd), "IT重置登录", email);
        userId = jdbc.queryForObject("SELECT id FROM sys_user WHERE username = ?", Long.class, username);
        jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, 2)", userId);

        // ---------- 0. 改密前：旧密码可登录 ----------
        assertTrue(canLogin(username, oldPwd), "准备阶段：旧密码应能登录");

        // ---------- 1. 用户名对、邮箱对 → 重置成功 ----------
        ResponseEntity<String> ok = postReset(username, email, newPwd, newPwd);
        assertEquals(HttpStatus.FOUND, ok.getStatusCode(), "重置应返回 302 重定向");
        assertTrue(String.valueOf(ok.getHeaders().getLocation()).endsWith("/login"),
                "成功应重定向到登录页，实际：" + ok.getHeaders().getLocation());

        // 库里密码确实变了，且是 BCrypt
        String hash = jdbc.queryForObject("SELECT password FROM sys_user WHERE id = ?", String.class, userId);
        assertTrue(hash.startsWith("$2"), "密码应为 BCrypt： " + hash);
        assertTrue(encoder.matches(newPwd, hash), "库中哈希应匹配新密码");

        // ---------- 2. 关键断言：用新密码真的能登录 ----------
        assertTrue(canLogin(username, newPwd), "★ 重置后必须能用新密码登录（本次修复的核心）");
        assertFalse(canLogin(username, oldPwd), "旧密码应已失效");

        // ---------- 3. 用户行其它字段没被 NULL 覆写 ----------
        var row = jdbc.queryForMap(
                "SELECT username, real_name, email, status, deleted FROM sys_user WHERE id = ?", userId);
        assertEquals(username, row.get("username"), "username 不应被清空");
        assertEquals("IT重置登录", row.get("real_name"), "real_name 不应被清空");
        assertEquals(email, row.get("email"), "email 不应被清空");
        assertEquals(1, ((Number) row.get("status")).intValue(), "status 不应被改");
        assertEquals(0, ((Number) row.get("deleted")).intValue(), "deleted 不应被改");

        // ---------- 4. 用户名对但邮箱不对 → 拒绝，且密码不变 ----------
        String hashBefore = jdbc.queryForObject("SELECT password FROM sys_user WHERE id = ?", String.class, userId);
        ResponseEntity<String> wrongEmail = postReset(username, "someoneelse@qq.com", "hacked123", "hacked123");
        assertEquals(HttpStatus.FOUND, wrongEmail.getStatusCode());
        assertTrue(String.valueOf(wrongEmail.getHeaders().getLocation()).contains("/forgot-password"),
                "失败应重定向回忘记密码页");
        assertEquals(hashBefore, jdbc.queryForObject(
                        "SELECT password FROM sys_user WHERE id = ?", String.class, userId),
                "★ 邮箱不匹配时密码必须原封不动");
        assertTrue(canLogin(username, newPwd), "仍应能用原新密码登录");

        // ---------- 5. 邮箱对但用户名不对 → 拒绝，且密码不变 ----------
        postReset("nonexistent-" + username, email, "hacked456", "hacked456");
        assertEquals(hashBefore, jdbc.queryForObject(
                        "SELECT password FROM sys_user WHERE id = ?", String.class, userId),
                "★ 用户名不匹配时密码必须原封不动");
        assertTrue(canLogin(username, newPwd), "仍应能用原新密码登录");
    }

    /** 打真实 /forgot-password 端点 */
    private ResponseEntity<String> postReset(String u, String e, String pwd, String confirm) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", u);
        form.add("email", e);
        form.add("verifyCode", "000000");   // app.mail.enabled=false 时该参数被忽略
        form.add("newPassword", pwd);
        form.add("confirmPassword", confirm);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        // 不跟随重定向 —— 要靠 Location 判断成败
        return rest.postForEntity("/forgot-password", new HttpEntity<>(form, headers), String.class);
    }

    /** 打真实 Spring Security 登录端点，判断是否登录成功 */
    private boolean canLogin(String u, String pwd) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", u);
        form.add("password", pwd);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

        // 用独立 RestTemplate 以保留 Cookie（登录成功后需要会话），且不自动跟随重定向
        var client = new org.springframework.web.client.RestTemplate();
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
        System.out.println("[PasswordResetLoginIT] 登录 " + u + " → HTTP " + resp.getStatusCode()
                + " Location=" + location + " ⇒ " + (success ? "成功" : "失败"));
        return success;
    }
}
