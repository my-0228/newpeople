package com.freshman.service;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.freshman.config.MailProperties;
import com.freshman.entity.User;
import com.freshman.mapper.UserMapper;
import com.freshman.mapper.UserRoleMapper;
import com.freshman.service.impl.UserServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 忘记密码（用户名 + 邮箱双重核实，外加**邮箱验证码**）的单元测试。
 *
 * 这是本次改动里**安全相关性最高**的一段代码，测试重点不是"成功路径能跑通"，
 * 而是逐条钉住那些"一旦写错就会造成越权、误改或用户登不上"的行为：
 *
 *  ① 用户名与邮箱必须**同时**对上 → 否则拒绝，且绝不改动任何密码（防越权）
 *  ② 用户名对但邮箱不对 / 邮箱对但用户名不对 → 拒绝
 *  ③ 邮箱验证码开启后：**没有验证码或验证码错误一律不能改密**
 *  ④ 验证码校验失败会计入限流；验证码错误不消耗"账号是否存在"的信息
 *  ⑤ 账号被禁用 → 拒绝，且提示文案与"用户名不存在"一致（不泄露账号存在性）
 *  ⑥ 连续失败必须触发限流（防暴力枚举）
 *  ⑦ 新密码必须 BCrypt 加密后再落库，绝不能明文写进去
 *  ⑧ 只更新 password 字段（不能把整行覆写、误清 real_name/email/status 等）
 *  ⑨ verifyIdentityForReset（发送验证码前的核实）**无副作用**，绝不写库
 */
class UserServicePasswordResetTest {

    private UserMapper userMapper;
    private UserServiceImpl service;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();

    /** 验证码初始为"关闭"，以单独用例验证"开启后必须校验验证码" */
    private MailProperties mailProps;
    private EmailCodeService emailCodeService;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        mailProps = new MailProperties();
        mailProps.setEnabled(false);
        emailCodeService = mock(EmailCodeService.class);

        service = new UserServiceImpl(encoder, mock(UserRoleMapper.class), mailProps, emailCodeService);
        ReflectionTestUtils.setField(service, "baseMapper", userMapper);
    }

    // ==================== 辅助 ====================

    /** 每个用例用独立用户名：限流计数是**进程内静态**的，共用会互相污染 */
    private String freshName() {
        return "u" + UUID.randomUUID().toString().substring(0, 8);
    }

    private String emailOf(String username) {
        return username + "@nepu.edu.cn";
    }

    private User user(long id, String username, String rawPassword, int status) {
        User u = new User();
        u.setId(id);
        u.setUsername(username);
        u.setEmail(emailOf(username));
        u.setPassword(encoder.encode(rawPassword));
        u.setStatus(status);
        return u;
    }

    /**
     * stub 按用户名查询。
     *
     * 注意：UserServiceImpl.findByUsername 用的是 {@code getOne(wrapper)}，
     * 而 MyBatis-Plus 的 getOne 内部会调用 **两参数重载**
     * {@code baseMapper.selectOne(wrapper, true)}（throwEx=true）。
     * 只 stub 单参数 selectOne 是**拦不住**这个调用的，会静默返回 null，
     * 表现为"用户名明明存在却判定不存在"。因此两个重载都要 stub。
     * （此坑由调试确认，不是推断。）
     */
    private void stubUser(User u) {
        List<User> result = (u == null) ? List.of() : List.of(u);
        when(userMapper.selectOne(any(Wrapper.class), anyBoolean())).thenReturn(u);
        when(userMapper.selectList(any(Wrapper.class))).thenReturn(result);
    }

    /** 开启验证码模式，并让验证码校验通过 */
    private void enableCodeAndAccept() {
        mailProps.setEnabled(true);
        when(emailCodeService.verify(any(), any()))
                .thenReturn(new EmailCodeService.VerifyResult(EmailCodeService.VerifyOutcome.OK, "通过"));
    }

    // ==================== ① 成功路径 ====================

    @Test
    @DisplayName("用户名与邮箱都匹配 → 重置成功，密码以 BCrypt 落库，且只更新 password 字段")
    void resetSucceedsWhenUsernameAndEmailBothMatch() {
        String name = freshName();
        stubUser(user(7L, name, "oldpass", 1));

        UserService.ResetResult r =
                service.resetPasswordByEmail(name, emailOf(name), null, "newpass123", "newpass123");

        assertTrue(r.isSuccess(), "两者都匹配时应成功：" + r.message());
        assertEquals(name, r.username(), "应回传账号名，供登录页回填");

        var captor = org.mockito.ArgumentCaptor.forClass(User.class);
        verify(userMapper, times(1)).updateById(captor.capture());
        User patch = captor.getValue();
        assertEquals(7L, patch.getId(), "应更新正确的用户");
        assertNotEquals("newpass123", patch.getPassword(), "绝不能明文落库");
        assertTrue(patch.getPassword().startsWith("$2"), "应为 BCrypt 哈希");
        assertTrue(encoder.matches("newpass123", patch.getPassword()), "新密码应可被校验通过");
        assertNull(patch.getUsername(), "不应携带其它字段（避免整行覆写）");
        assertNull(patch.getEmail(), "不应携带其它字段（避免整行覆写）");
        assertNull(patch.getStatus(), "不应携带其它字段（避免整行覆写）");
    }

    @Test
    @DisplayName("用户名与邮箱匹配均忽略大小写与首尾空格")
    void matchingIgnoresCaseAndWhitespace() {
        String name = freshName();
        stubUser(user(3L, name, "oldpass", 1));

        UserService.ResetResult r = service.resetPasswordByEmail(
                "  " + name.toUpperCase() + "  ",
                "  " + emailOf(name).toUpperCase() + "  ",
                null, "abcd1234", "abcd1234");

        assertTrue(r.isSuccess(), "大小写/空格不应影响匹配：" + r.message());
    }

    // ==================== ② 越权/误操作防护 ====================

    @Test
    @DisplayName("用户名对但邮箱不对 → 拒绝，且绝不改动密码（『改完登不上』的主要成因）")
    void wrongEmailIsRejectedEvenIfUsernameExists() {
        String name = freshName();
        stubUser(user(5L, name, "oldpass", 1));

        UserService.ResetResult r =
                service.resetPasswordByEmail(name, "someoneelse@qq.com", null, "newpass123", "newpass123");

        assertFalse(r.isSuccess(), "邮箱对不上必须拒绝");
        assertEquals(UserService.ResetResult.Outcome.NOT_MATCHED, r.outcome());
        assertNull(r.username());
        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("邮箱对但用户名不对 → 拒绝，且绝不改动密码")
    void wrongUsernameIsRejectedEvenIfEmailExists() {
        String name = freshName();
        stubUser(null);

        UserService.ResetResult r =
                service.resetPasswordByEmail("nonexistent-user", emailOf(name), null, "newpass123", "newpass123");

        assertFalse(r.isSuccess(), "用户名对不上必须拒绝");
        assertEquals(UserService.ResetResult.Outcome.NOT_MATCHED, r.outcome());
        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("账号没有登记邮箱 → 拒绝（不能因为『填了任意邮箱』就放行）")
    void accountWithoutEmailIsRejected() {
        String name = freshName();
        User u = user(6L, name, "oldpass", 1);
        u.setEmail(null);
        stubUser(u);

        UserService.ResetResult r =
                service.resetPasswordByEmail(name, "any@qq.com", null, "newpass123", "newpass123");

        assertFalse(r.isSuccess());
        assertEquals(UserService.ResetResult.Outcome.NOT_MATCHED, r.outcome());
        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("账号被禁用 → 拒绝，且提示文案与『用户名不存在』完全一致（不泄露账号存在性）")
    void disabledAccountIsRejectedWithSameMessageAsNotFound() {
        stubUser(null);
        String nameA = freshName();
        String msgNotFound = service.resetPasswordByEmail(
                nameA, emailOf(nameA), null, "newpass123", "newpass123").message();

        String nameB = freshName();
        stubUser(user(9L, nameB, "oldpass", 0));
        UserService.ResetResult r =
                service.resetPasswordByEmail(nameB, emailOf(nameB), null, "newpass123", "newpass123");

        assertFalse(r.isSuccess());
        assertEquals(UserService.ResetResult.Outcome.NOT_MATCHED, r.outcome());
        assertEquals(msgNotFound, r.message(), "两种失败必须同文案，否则可用来试探账号是否存在");
        verify(userMapper, never()).updateById(any(User.class));
    }

    // ==================== ③ 邮箱验证码 ====================

    @Test
    @DisplayName("★ 验证码开启后：不填验证码 → 拒绝改密（这是本次需求的核心）")
    void whenCodeEnabledMissingCodeIsRejectedAndPasswordUnchanged() {
        String name = freshName();
        stubUser(user(30L, name, "oldpass", 1));
        mailProps.setEnabled(true);
        // 未提供验证码时，真实 EmailCodeService 会返回 NO_CODE
        when(emailCodeService.verify(any(), any()))
                .thenReturn(new EmailCodeService.VerifyResult(
                        EmailCodeService.VerifyOutcome.NO_CODE, "验证码不存在或已失效，请重新获取"));

        UserService.ResetResult r =
                service.resetPasswordByEmail(name, emailOf(name), null, "newpass123", "newpass123");

        assertFalse(r.isSuccess(), "开启验证码后没填验证码必须拒绝");
        assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT, r.outcome());
        assertTrue(r.message().contains("验证码"), r.message());
        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("★ 验证码错误 → 拒绝改密，且提示剩余次数")
    void whenCodeWrongPasswordIsUnchanged() {
        String name = freshName();
        stubUser(user(31L, name, "oldpass", 1));
        mailProps.setEnabled(true);
        when(emailCodeService.verify(any(), any()))
                .thenReturn(new EmailCodeService.VerifyResult(
                        EmailCodeService.VerifyOutcome.MISMATCH, "验证码错误，还可尝试 4 次"));

        UserService.ResetResult r =
                service.resetPasswordByEmail(name, emailOf(name), "000000", "newpass123", "newpass123");

        assertFalse(r.isSuccess());
        assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT, r.outcome());
        assertTrue(r.message().contains("还可尝试"), r.message());
        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("★ 验证码次数超限 → 拒绝改密")
    void whenCodeAttemptsExhaustedPasswordIsUnchanged() {
        String name = freshName();
        stubUser(user(32L, name, "oldpass", 1));
        mailProps.setEnabled(true);
        when(emailCodeService.verify(any(), any()))
                .thenReturn(new EmailCodeService.VerifyResult(
                        EmailCodeService.VerifyOutcome.TOO_MANY_ATTEMPTS, "验证码错误次数过多，请重新获取"));

        UserService.ResetResult r =
                service.resetPasswordByEmail(name, emailOf(name), "123456", "newpass123", "newpass123");

        assertFalse(r.isSuccess());
        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("★ 验证码正确 → 正常改密，且校验对象是**库中登记的邮箱**（不是前端传值）")
    void whenCodeCorrectPasswordIsUpdatedAndCodeCheckedAgainstStoredEmail() {
        String name = freshName();
        stubUser(user(33L, name, "oldpass", 1));
        enableCodeAndAccept();

        UserService.ResetResult r =
                service.resetPasswordByEmail(name, emailOf(name), "123456", "newpass123", "newpass123");

        assertTrue(r.isSuccess(), r.message());
        // 关键：verify 收到的是**库里的邮箱**，攻击者无法把验证码引到自己邮箱
        verify(emailCodeService).verify(eq(emailOf(name)), eq("123456"));
        verify(userMapper).updateById(any(User.class));
    }

    @Test
    @DisplayName("验证码关闭时忽略该参数（本地开发模式）")
    void whenCodeDisabledVerifyCodeIsIgnored() {
        String name = freshName();
        stubUser(user(34L, name, "oldpass", 1));
        assertFalse(mailProps.isEnabled());

        UserService.ResetResult r =
                service.resetPasswordByEmail(name, emailOf(name), "随便填", "newpass123", "newpass123");

        assertTrue(r.isSuccess(), "关闭验证码时应忽略该参数直接放行：" + r.message());
        verify(emailCodeService, never()).verify(any(), any());
    }

    // ==================== ③' 发送验证码前的身份核实（无副作用） ====================

    @Test
    @DisplayName("★ verifyIdentityForReset 核实通过且**绝不写库**")
    void verifyIdentityHasNoSideEffects() {
        String name = freshName();
        stubUser(user(40L, name, "oldpass", 1));

        UserService.ResetResult r = service.verifyIdentityForReset(name, emailOf(name));

        assertTrue(r.isSuccess(), r.message());
        assertNull(r.username(), "该步骤不应回传 username，避免调用方误以为已可改密");
        verify(userMapper, never()).updateById(any(User.class));
        verify(userMapper, never()).insert(any(User.class));
    }

    @Test
    @DisplayName("★ verifyIdentityForReset 在用户名/邮箱不匹配时拒绝")
    void verifyIdentityRejectsMismatch() {
        String name = freshName();
        stubUser(user(41L, name, "oldpass", 1));

        var wrongEmail = service.verifyIdentityForReset(name, "other@qq.com");
        assertFalse(wrongEmail.isSuccess());
        assertEquals(UserService.ResetResult.Outcome.NOT_MATCHED, wrongEmail.outcome());

        stubUser(null);
        var wrongUser = service.verifyIdentityForReset("nobody", emailOf(name));
        assertFalse(wrongUser.isSuccess());
        assertEquals(UserService.ResetResult.Outcome.NOT_MATCHED, wrongUser.outcome());

        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("verifyIdentityForReset 对空输入/非法邮箱返回 INVALID_INPUT 且不查库")
    void verifyIdentityValidatesInput() {
        assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT,
                service.verifyIdentityForReset("", "a@b.com").outcome());
        assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT,
                service.verifyIdentityForReset("  ", "a@b.com").outcome());
        assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT,
                service.verifyIdentityForReset("someone", "notanemail").outcome());
        verify(userMapper, never()).selectOne(any(Wrapper.class), anyBoolean());
    }

    // ==================== ④ 输入校验 ====================

    @Test
    @DisplayName("用户名空 / 邮箱格式非法 / 密码过短 / 两次不一致 → 均拒绝，且不写库")
    void invalidInputIsRejected() {
        String name = freshName();

        assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT,
                service.resetPasswordByEmail("", emailOf(name), null, "newpass123", "newpass123").outcome());
        assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT,
                service.resetPasswordByEmail("   ", emailOf(name), null, "newpass123", "newpass123").outcome());

        for (String bad : List.of("", "   ", "notanemail", "a@b", "@nepu.edu.cn", "a b@nepu.edu.cn")) {
            assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT,
                    service.resetPasswordByEmail(name, bad, null, "newpass123", "newpass123").outcome(),
                    "非法邮箱：" + bad);
        }

        assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT,
                service.resetPasswordByEmail(name, emailOf(name), null, "123", "123").outcome());

        var mismatch = service.resetPasswordByEmail(name, emailOf(name), null, "newpass123", "newpass124");
        assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT, mismatch.outcome());
        assertTrue(mismatch.message().contains("不一致"), mismatch.message());

        assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT,
                service.resetPasswordByEmail(name, emailOf(name), null, null, null).outcome());

        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("新密码与原密码相同 → 拒绝（否则『重置成功』是误导）")
    void samePasswordAsBeforeIsRejected() {
        String name = freshName();
        stubUser(user(5L, name, "samepass", 1));

        UserService.ResetResult r =
                service.resetPasswordByEmail(name, emailOf(name), null, "samepass", "samepass");

        assertFalse(r.isSuccess());
        assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT, r.outcome());
        assertTrue(r.message().contains("不能与原密码相同"), r.message());
        verify(userMapper, never()).updateById(any(User.class));
    }

    // ==================== ⑤ 限流 ====================

    @Test
    @DisplayName("连续失败达到阈值后触发限流，之后即使信息正确也被拒（防暴力枚举）")
    void repeatedFailuresTriggerRateLimit() {
        String name = freshName();
        stubUser(null);

        for (int i = 0; i < 10; i++) {
            var r = service.resetPasswordByEmail(name, emailOf(name), null, "newpass123", "newpass123");
            assertEquals(UserService.ResetResult.Outcome.NOT_MATCHED, r.outcome(), "第 " + (i + 1) + " 次");
        }

        var limited = service.resetPasswordByEmail(name, emailOf(name), null, "newpass123", "newpass123");
        assertEquals(UserService.ResetResult.Outcome.RATE_LIMITED, limited.outcome(),
                "超过阈值应限流：" + limited.message());
        assertTrue(limited.message().contains("分钟"), limited.message());
    }

    @Test
    @DisplayName("验证码错误也计入限流（防止绕过限流反复猜验证码）")
    void codeFailuresAlsoCountTowardRateLimit() {
        String name = freshName();
        stubUser(user(50L, name, "oldpass", 1));
        mailProps.setEnabled(true);
        when(emailCodeService.verify(any(), any()))
                .thenReturn(new EmailCodeService.VerifyResult(
                        EmailCodeService.VerifyOutcome.MISMATCH, "验证码错误"));

        for (int i = 0; i < 10; i++) {
            assertEquals(UserService.ResetResult.Outcome.INVALID_INPUT,
                    service.resetPasswordByEmail(name, emailOf(name), "000000", "newpass123", "newpass123").outcome(),
                    "第 " + (i + 1) + " 次");
        }
        assertEquals(UserService.ResetResult.Outcome.RATE_LIMITED,
                service.resetPasswordByEmail(name, emailOf(name), "000000", "newpass123", "newpass123").outcome(),
                "验证码连错 10 次后应触发限流");
    }

    @Test
    @DisplayName("成功一次后应清零失败计数，不会被之前的失败拖累")
    void successClearsFailureCounter() {
        String name = freshName();

        stubUser(null);
        for (int i = 0; i < 5; i++) {
            service.resetPasswordByEmail(name, emailOf(name), null, "newpass123", "newpass123");
        }

        stubUser(user(11L, name, "oldpass", 1));
        assertTrue(service.resetPasswordByEmail(name, emailOf(name), null, "newpass123", "newpass123").isSuccess());

        stubUser(null);
        for (int i = 0; i < 9; i++) {
            assertEquals(UserService.ResetResult.Outcome.NOT_MATCHED,
                    service.resetPasswordByEmail(name, emailOf(name), null, "newpass123", "newpass123").outcome(),
                    "成功后计数应已清零，第 " + (i + 1) + " 次不应限流");
        }
    }

    @Test
    @DisplayName("限流按用户名隔离：一个账号被限流不影响其它账号")
    void rateLimitIsPerUsername() {
        String attacked = freshName();
        String other = freshName();
        stubUser(null);

        for (int i = 0; i < 11; i++) {
            service.resetPasswordByEmail(attacked, emailOf(attacked), null, "newpass123", "newpass123");
        }
        assertEquals(UserService.ResetResult.Outcome.RATE_LIMITED,
                service.resetPasswordByEmail(attacked, emailOf(attacked), null, "newpass123", "newpass123").outcome());

        assertEquals(UserService.ResetResult.Outcome.NOT_MATCHED,
                service.resetPasswordByEmail(other, emailOf(other), null, "newpass123", "newpass123").outcome(),
                "其它账号不应被牵连（校园网共享出口 IP，按 IP 限流会误伤）");
    }

    // ==================== ⑥ 边界 ====================

    @Test
    @DisplayName("按用户名查询：空用户名返回 null 且不查库")
    void findByUsernameBlankReturnsNull() {
        assertNull(service.findByUsername(null));
        assertNull(service.findByUsername("   "));
        verify(userMapper, never()).selectOne(any(Wrapper.class), anyBoolean());
    }

    @Test
    @DisplayName("重置后回传的 username 必须是库里的真实用户名（供登录页回填，避免用户登错账号）")
    void successEchoesCanonicalUsernameFromDatabase() {
        String name = freshName();
        stubUser(user(20L, name, "oldpass", 1));

        UserService.ResetResult r = service.resetPasswordByEmail(
                name.toUpperCase(), emailOf(name).toUpperCase(), null, "newpass123", "newpass123");

        assertTrue(r.isSuccess(), r.message());
        assertEquals(name, r.username(), "应回传库中的规范用户名（小写），而不是用户输入的写法");
        assertTrue(r.message().contains(name), "提示语里应写明改的是哪个账号：" + r.message());
    }
}
