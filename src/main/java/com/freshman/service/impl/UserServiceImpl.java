package com.freshman.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.freshman.entity.User;
import com.freshman.entity.UserRole;
import com.freshman.mapper.UserMapper;
import com.freshman.mapper.UserRoleMapper;
import com.freshman.service.UserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 用户服务实现类
 * 功能：实现用户相关的业务逻辑，包括：
 *       1. 用户注册（用户名唯一性检查 + BCrypt密码加密 + 角色分配）
 *       2. 根据用户名查询用户
 *       3. 更新用户最后登录时间
 * 负责成员：D (Team Lead)
 * 所属模块：系统管理 / 用户模块
 *
 * @author D (Team Lead)
 * @version 1.0
 */
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements UserService {

    private final PasswordEncoder passwordEncoder;
    private final UserRoleMapper userRoleMapper;

    /**
     * 构造器注入PasswordEncoder和UserRoleMapper
     * @param passwordEncoder BCrypt密码编码器，用于密码加密
     * @param userRoleMapper 用户角色关联数据访问层
     */
    public UserServiceImpl(PasswordEncoder passwordEncoder, UserRoleMapper userRoleMapper,
                           com.freshman.config.MailProperties mailProperties,
                           com.freshman.service.EmailCodeService emailCodeService) {
        this.passwordEncoder = passwordEncoder;
        this.userRoleMapper = userRoleMapper;
        this.mailProperties = mailProperties;
        this.emailCodeService = emailCodeService;
    }

    /** 邮件配置：决定"是否强制邮箱验证码"（app.mail.enabled） */
    private final com.freshman.config.MailProperties mailProperties;

    /** 验证码服务：生成/校验（可能为 null —— 未引入邮件模块时退化为无验证码模式） */
    private final com.freshman.service.EmailCodeService emailCodeService;

    /** 是否要求邮箱验证码：邮件启用且验证码服务可用 */
    private boolean codeRequired() {
        return mailProperties != null && mailProperties.isEnabled() && emailCodeService != null;
    }

    /**
     * 用户注册
     * 流程：1. 检查用户名是否已被占用 2. 使用BCrypt加密密码 3. 设置默认状态为正常 4. 保存到数据库 5. 分配学生角色
     *
     * @param user 待注册的用户实体
     * @return true-注册成功 false-用户名已存在导致注册失败
     */
    @Override
    @Transactional
    public boolean register(User user) {
        // 检查用户名是否已存在，保证用户名唯一性
        if (findByUsername(user.getUsername()) != null) {
            return false;
        }
        // 使用BCrypt算法对密码进行不可逆加密，确保密码安全存储
        user.setPassword(passwordEncoder.encode(user.getPassword()));
        // 设置用户状态为正常（1-正常）
        user.setStatus(1);
        // 调用MyBatis-Plus的save方法将用户信息写入数据库
        boolean saved = save(user);
        if (saved) {
            // 分配默认学生角色（role_id=2 对应 ROLE_STUDENT）
            UserRole userRole = new UserRole();
            userRole.setUserId(user.getId());
            userRole.setRoleId(2L);
            userRoleMapper.insert(userRole);
        }
        return saved;
    }

    /**
     * 根据用户名查询用户
     * 功能：使用LambdaQueryWrapper构建查询条件，精确匹配用户名
     *
     * @param username 用户名，为空或空白时直接返回null
     * @return 查询到的用户实体，不存在则返回null
     */
    @Override
    public User findByUsername(String username) {
        // 参数校验：用户名为空或纯空白字符串时直接返回null
        if (StrUtil.isBlank(username)) {
            return null;
        }
        // 构建Lambda查询条件：精确匹配用户名
        LambdaQueryWrapper<User> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(User::getUsername, username);
        // 执行查询，返回单条记录
        return getOne(wrapper);
    }

    /**
     * 更新用户最后登录时间
     * 功能：将指定用户的最后登录时间更新为当前时间
     *
     * @param userId 用户ID
     */
    @Override
    public void updateLastLoginTime(Long userId) {
        User user = new User();
        user.setId(userId);
        // 设置最后登录时间为当前系统时间
        user.setLastLoginTime(LocalDateTime.now());
        // 只更新最后登录时间字段，不影响其他字段
        updateById(user);
    }

    // ==================== 忘记密码 ====================

    private static final Logger log = LoggerFactory.getLogger(UserServiceImpl.class);

    /** 密码最小长度（与注册/改密保持同一口径） */
    private static final int MIN_PASSWORD_LENGTH = 6;

    /** 限流窗口（毫秒）与窗口内允许的失败次数 */
    private static final long RATE_WINDOW_MS = 15 * 60 * 1000L;
    private static final int RATE_MAX_ATTEMPTS = 10;

    /**
     * 单个邮箱的失败计数（窗口起点 + 窗口内失败次数）。
     *
     * 注意 windowStart 必须是 **long**：System.currentTimeMillis() 约 1.79e12，
     * 远超 int 上限（约 2.1e9），早期实现用 int 存时间戳会溢出成负数，
     * 导致"窗口永远已过期"、计数每次都被重置为 1，限流彻底失效
     * （已被单元测试抓出：连打 12 次计数仍为 1）。时间戳一律用 long。
     */
    private static final class AttemptRecord {
        long windowStart;
        int count;

        AttemptRecord(long windowStart) {
            this.windowStart = windowStart;
        }
    }

    /**
     * 失败尝试记录表：key = 规范化后的邮箱。
     *
     * 为什么按邮箱限流而不是按 IP：本功能是"忘记密码"，攻击者只需要知道邮箱即可尝试，
     * 且校园网/代理会让大量用户共享同一出口 IP —— 按 IP 限流会误伤正常用户。
     * 按邮箱限流则精确针对被攻击的那个账号。
     *
     * 这是**进程内**限流（重启即清空），对单体应用足够；
     * 多实例部署时应换成 Redis 等共享存储，否则限流形同虚设。
     */
    private static final java.util.Map<String, AttemptRecord> ATTEMPTS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 简单邮箱格式校验：够挡住明显垃圾输入，不做完整 RFC 校验 */
    private static final java.util.regex.Pattern EMAIL_PATTERN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");

    /**
     * 按邮箱查询用户
     *
     * 说明：sys_user.email 无唯一约束，库中确实存在同一邮箱对应两个账号的数据，
     * 因此这里返回列表交给上层判定歧义，**不做 getOne()**（那会在多行时直接抛异常）。
     */
    @Override
    public java.util.List<User> findByEmail(String email) {
        if (StrUtil.isBlank(email)) {
            return java.util.List.of();
        }
        LambdaQueryWrapper<User> wrapper = new LambdaQueryWrapper<>();
        // 归一化：trim + 忽略大小写（邮箱大小写不敏感，避免"Admin@x.com"匹配不上）
        wrapper.apply("LOWER(TRIM(email)) = {0}", email.trim().toLowerCase());
        return list(wrapper);
    }

    @Override
    @Transactional
    public ResetResult resetPasswordByEmail(String username, String email, String verifyCode,
                                            String newPassword, String confirmPassword) {
        // ---------- 1. 输入校验（这些可以明确告知原因，不涉及账号存在性） ----------
        String user = username == null ? "" : username.trim();
        String normalizedEmail = email == null ? "" : email.trim().toLowerCase();

        if (user.isEmpty()) {
            return ResetResult.fail(ResetResult.Outcome.INVALID_INPUT, "请输入用户名");
        }
        if (normalizedEmail.isEmpty() || !EMAIL_PATTERN.matcher(normalizedEmail).matches()) {
            return ResetResult.fail(ResetResult.Outcome.INVALID_INPUT, "请输入正确的邮箱地址");
        }
        if (newPassword == null || newPassword.length() < MIN_PASSWORD_LENGTH) {
            return ResetResult.fail(ResetResult.Outcome.INVALID_INPUT,
                    "新密码长度不能少于 " + MIN_PASSWORD_LENGTH + " 位");
        }
        if (!newPassword.equals(confirmPassword)) {
            return ResetResult.fail(ResetResult.Outcome.INVALID_INPUT, "两次输入的密码不一致");
        }

        // ---------- 2. 限流：按用户名计数（用户名是本次操作的唯一标识） ----------
        String rateKey = user.toLowerCase();
        if (isRateLimited(rateKey)) {
            log.warn("[忘记密码] 用户名 {} 触发限流，拒绝重置请求", user);
            return ResetResult.fail(ResetResult.Outcome.RATE_LIMITED,
                    "尝试次数过多，请 " + (RATE_WINDOW_MS / 60000) + " 分钟后再试");
        }

        // ---------- 3~5. 身份核实（用户名 + 邮箱 + 账号状态），与"发送验证码"共用同一套判定 ----------
        final String mismatchMsg = "用户名与邮箱不匹配，无法重置密码。请确认两者属于同一账号";
        User target = resolveVerifiedUser(user, normalizedEmail, rateKey, mismatchMsg);
        if (target == null) {
            return ResetResult.fail(ResetResult.Outcome.NOT_MATCHED, mismatchMsg);
        }

        // ---------- 5.5 邮箱验证码（app.mail.enabled=true 时强制） ----------
        // 校验对象是**数据库中登记的邮箱**（上一步已确认与输入一致），
        // 因此攻击者无法把验证码引到自己邮箱。
        if (codeRequired()) {
            var vr = emailCodeService.verify(storedEmailOf(target), verifyCode);
            if (!vr.isOk()) {
                recordFailure(rateKey);
                log.info("[忘记密码] 账号 {} 邮箱验证码校验未通过：{}", user, vr.outcome());
                // 验证码相关失败用 INVALID_INPUT：这是用户可自行修正的输入问题，
                // 且与"账号是否存在"无关，不构成信息泄露
                return ResetResult.fail(ResetResult.Outcome.INVALID_INPUT, vr.message());
            }
            log.info("[忘记密码] 账号 {} 邮箱验证码校验通过", user);
        }

        // ---------- 6. 新密码不得与原密码相同（否则"重置成功"其实什么也没改，属于误导） ----------
        if (passwordEncoder.matches(newPassword, target.getPassword())) {
            recordFailure(rateKey);
            return ResetResult.fail(ResetResult.Outcome.INVALID_INPUT, "新密码不能与原密码相同");
        }

        // ---------- 7. 加密落库 ----------
        User patch = new User();
        patch.setId(target.getId());
        patch.setPassword(passwordEncoder.encode(newPassword));
        updateById(patch);

        clearAttempts(rateKey);
        log.info("[忘记密码] 账号 {} 通过邮箱 {} 重置密码成功", target.getUsername(), maskEmail(normalizedEmail));

        return ResetResult.success(target.getUsername(),
                "密码重置成功，请使用新密码登录（账号：" + target.getUsername() + "）");
    }

    @Override
    public ResetResult verifyIdentityForReset(String username, String email) {
        String user = username == null ? "" : username.trim();
        String normalizedEmail = email == null ? "" : email.trim().toLowerCase();

        if (user.isEmpty()) {
            return ResetResult.fail(ResetResult.Outcome.INVALID_INPUT, "请输入用户名");
        }
        if (normalizedEmail.isEmpty() || !EMAIL_PATTERN.matcher(normalizedEmail).matches()) {
            return ResetResult.fail(ResetResult.Outcome.INVALID_INPUT, "请输入正确的邮箱地址");
        }

        String rateKey = user.toLowerCase();
        if (isRateLimited(rateKey)) {
            return ResetResult.fail(ResetResult.Outcome.RATE_LIMITED,
                    "尝试次数过多，请 " + (RATE_WINDOW_MS / 60000) + " 分钟后再试");
        }

        String mismatchMsg = "用户名与邮箱不匹配，无法重置密码。请确认两者属于同一账号";
        User target = resolveVerifiedUser(user, normalizedEmail, rateKey, mismatchMsg);
        if (target == null) {
            return ResetResult.fail(ResetResult.Outcome.NOT_MATCHED, mismatchMsg);
        }
        // 本方法**无副作用**：不返回 username，避免调用方误以为已可改密
        return ResetResult.success(null, "身份核实通过");
    }

    // ---------- 身份核实的公共实现 ----------

    /**
     * 按用户名查账号并核实邮箱、状态。
     *
     * 抽成公共方法是为了让"发送验证码"与"重置密码"两步**共用同一套判定**，
     * 否则两处逻辑一旦分叉，就会出现"验证码发得出去、密码却改不了"这类不一致。
     *
     * @return 核实通过的账号；null 表示核实失败（失败原因由调用方统一回话，且已计入限流）
     */
    private User resolveVerifiedUser(String username, String normalizedEmail,
                                     String rateKey, String mismatchMsg) {
        User target = findByUsername(username);
        if (target == null) {
            recordFailure(rateKey);
            log.info("[忘记密码] 用户名 {} 不存在，已拒绝", username);
            return null;
        }
        String storedEmail = storedEmailOf(target);
        if (storedEmail.isEmpty() || !storedEmail.equals(normalizedEmail)) {
            recordFailure(rateKey);
            log.info("[忘记密码] 用户名 {} 与邮箱 {} 不匹配（库中为 {}），已拒绝",
                    username, maskEmail(normalizedEmail),
                    storedEmail.isEmpty() ? "空" : maskEmail(storedEmail));
            return null;
        }
        if (target.getStatus() != null && target.getStatus() == 0) {
            recordFailure(rateKey);
            log.info("[忘记密码] 账号 {} 已被禁用，拒绝", username);
            return null;
        }
        return target;
    }

    /** 取账号登记邮箱的规范化形式（空则返回空串） */
    private static String storedEmailOf(User u) {
        return u.getEmail() == null ? "" : u.getEmail().trim().toLowerCase();
    }

    // ---------- 限流与脱敏工具 ----------

    private boolean isRateLimited(String email) {
        AttemptRecord rec = ATTEMPTS.get(email);
        if (rec == null) {
            return false;
        }
        synchronized (rec) {
            if (System.currentTimeMillis() - rec.windowStart > RATE_WINDOW_MS) {
                ATTEMPTS.remove(email);   // 窗口已过，重新计数
                return false;
            }
            return rec.count >= RATE_MAX_ATTEMPTS;
        }
    }

    /**
     * 记录一次失败尝试。
     *
     * 关键点：窗口起点 windowStart **只在窗口开启时设置一次**，之后不再刷新。
     * 早期实现每失败一次就刷新起点，导致计数在窗口内永远涨不到阈值，限流形同虚设。
     * 现在的语义是：窗口内累计失败达阈值 → 拒绝，直到窗口过期才重新计数。
     */
    private void recordFailure(String email) {
        long now = System.currentTimeMillis();
        AttemptRecord rec = ATTEMPTS.computeIfAbsent(email, k -> new AttemptRecord(now));
        synchronized (rec) {
            // 窗口过期 → 重新开一个窗口（起点重置为现在）
            if (now - rec.windowStart > RATE_WINDOW_MS) {
                rec.count = 0;
                rec.windowStart = now;
            }
            rec.count++;
        }
    }

    private void clearAttempts(String email) {
        ATTEMPTS.remove(email);
    }

    /**
     * 邮箱脱敏后再进日志：日志里留明文邮箱属于不必要的个人信息暴露，
     * 但排查问题又需要能区分不同邮箱，因此保留首字符与域名。
     */
    private static String maskEmail(String email) {
        int at = email.indexOf('@');
        if (at <= 1) {
            return "***" + (at < 0 ? "" : email.substring(at));
        }
        return email.charAt(0) + "***" + email.substring(at);
    }
}
