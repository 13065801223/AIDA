package com.aida.auth;

import com.aida.auth.dto.LoginRequest;
import com.aida.auth.dto.LoginResponse;
import com.aida.auth.store.SysUserEntity;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.audit.AuditService;
import com.aida.config.AidaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Optional;

/**
 * 登录（M5-P3：单用户配置 → 多用户账号表）。
 *
 * <p>两种模式共用同一条令牌签发路径，差别只在"拿什么校验密码"：</p>
 * <ul>
 *   <li>{@code config}（桌面版默认）：仍校验 {@code aida.auth.single-user}，登录成功后
 *       确保 {@code sys_user} 里有对应行，令牌 subject 是该行的 ULID。桌面版用户体验
 *       一个字都没变，但业务表里的 user_id 从此是稳定身份而不是用户名。</li>
 *   <li>{@code db}（server）：按用户名查 {@code sys_user}，可停用、可改角色、可多账号。</li>
 * </ul>
 *
 * <p>失败路径刻意不区分"用户名不存在"与"密码错误"，且两条路径都跑一次 BCrypt——
 * 否则响应时间会泄露用户名是否存在。</p>
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final AidaProperties props;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final UserDirectory users;
    private final LoginThrottle throttle;
    private final AuditService audit;
    private final DeviceTokenService deviceTokens;
    /** 用于"用户不存在"分支的等时摘要，启动时现算，绝不参与任何真实校验。 */
    private final String dummyHash;

    public AuthService(AidaProperties props, PasswordEncoder passwordEncoder, JwtService jwtService,
                       UserDirectory users, LoginThrottle throttle, AuditService audit,
                       DeviceTokenService deviceTokens) {
        this.props = props;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.users = users;
        this.throttle = throttle;
        this.audit = audit;
        this.deviceTokens = deviceTokens;
        this.dummyHash = passwordEncoder.encode(java.util.UUID.randomUUID().toString());
    }

    public boolean multiUser() {
        return "db".equalsIgnoreCase(props.getAuth().getMode());
    }

    public LoginResponse login(LoginRequest request, String ip, String ua) {
        String key = (ip == null ? "unknown" : ip) + "|" + request.username();
        throttle.check(key);
        Optional<SysUserEntity> user = multiUser() ? loginByDatabase(request) : loginByConfig(request);
        if (user.isEmpty()) {
            throttle.onFailure(key);
            audit.record(null, "LOGIN_FAILED", request.username(), Map.of("mode", mode()), ip, null);
            log.warn("登录失败：username={} ip={} mode={}", request.username(), ip, mode());
            throw new BizException(ErrorCode.LOGIN_FAILED);
        }
        throttle.onSuccess(key);
        SysUserEntity entity = user.get();
        users.touchLogin(entity.getId());
        audit.record(entity.getId(), "LOGIN", entity.getUsername(),
                Map.of("role", entity.getRole(), "mode", mode()), ip, null);
        log.info("登录成功：username={} role={} mode={} remember={}",
                entity.getUsername(), entity.getRole(), mode(), request.remember());
        if (request.remember()) {
            deviceTokens.remember(entity, ua);
        }
        return issue(entity);
    }

    // ------------------------------------------------------------------ 分支

    /**
     * 本机凭据登录：不校验密码，只认"签发过的 token + 同一台机器"。
     *
     * <p>失败一律回 401（前端转登录页），不区分"没凭据/过期/换机"——
     * 对用户来说处理方式相同，区分只会给攻击者信息。</p>
     */
    public LoginResponse deviceLogin(String ip, String ua) {
        SysUserEntity entity = deviceTokens.login(ua)
                .orElseThrow(() -> new BizException(ErrorCode.DEVICE_TOKEN_INVALID));
        users.touchLogin(entity.getId());
        audit.record(entity.getId(), "LOGIN", entity.getUsername(), Map.of("mode", "device"), ip, null);
        log.info("本机凭据登录成功：username={}", entity.getUsername());
        return issue(entity);
    }

    private Optional<SysUserEntity> loginByDatabase(LoginRequest request) {
        Optional<SysUserEntity> found = users.findByUsername(request.username());
        // 账号不存在时也跑一次 BCrypt，抹平响应时间差异。
        // 用启动时现算的摘要而不是写死一个：写死的串一旦格式不合法，
        // BCrypt 会抛 IllegalArgumentException，等于把"用户不存在"变成 500。
        String hash = found.map(SysUserEntity::getPasswordHash).orElse(dummyHash);
        boolean matched = passwordEncoder.matches(request.password(), hash);
        return found.filter(user -> matched && "ACTIVE".equals(user.getStatus()));
    }

    private Optional<SysUserEntity> loginByConfig(LoginRequest request) {
        AidaProperties.Auth.SingleUser singleUser = props.getAuth().getSingleUser();
        boolean usernameMatched = StringUtils.hasText(singleUser.getUsername())
                && constantTimeEquals(singleUser.getUsername(), request.username());
        boolean passwordMatched = passwordEncoder.matches(request.password(), singleUser.getPasswordHash());
        if (!usernameMatched || !passwordMatched) {
            return Optional.empty();
        }
        // 配置模式也必须有库内身份：业务表的 user_id 是 ULID，历史行由 bootstrap 迁移
        return Optional.of(users.bootstrapAdmin(singleUser.getUsername(), singleUser.getPasswordHash(),
                singleUser.getDisplayName(), singleUser.getRole()));
    }

    private LoginResponse issue(SysUserEntity user) {
        String token = jwtService.issueAccessToken(user.getId(), user.getUsername(), user.getRole());
        return new LoginResponse(token, "Bearer", jwtService.accessTtlSeconds(),
                new LoginResponse.UserView(user.getUsername(), user.getDisplayName(), user.getRole(),
                        user.getId(), multiUser()));
    }

    private String mode() {
        return multiUser() ? "db" : "config";
    }

    private boolean constantTimeEquals(String expected, String actual) {
        if (actual == null) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }
}
