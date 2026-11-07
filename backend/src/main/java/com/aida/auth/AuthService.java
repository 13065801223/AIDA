package com.aida.auth;

import com.aida.auth.dto.LoginRequest;
import com.aida.auth.dto.LoginResponse;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.config.AidaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * M0 单用户登录：账号与 BCrypt 摘要来自配置，不落库；M1 换成 sys_user + RBAC。
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final AidaProperties props;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(AidaProperties props, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.props = props;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    public LoginResponse login(LoginRequest request) {
        AidaProperties.Auth.SingleUser singleUser = props.getAuth().getSingleUser();

        boolean usernameMatched = StringUtils.hasText(singleUser.getUsername())
                && constantTimeEquals(singleUser.getUsername(), request.username());
        // 用户名不匹配时也走一次 BCrypt 比对，避免用响应时间猜用户名
        boolean passwordMatched = passwordEncoder.matches(request.password(), singleUser.getPasswordHash());

        if (!usernameMatched || !passwordMatched) {
            log.warn("login failed: username={}", request.username());
            throw new BizException(ErrorCode.LOGIN_FAILED);
        }

        String token = jwtService.issueAccessToken(singleUser.getUsername(), singleUser.getRole());
        log.info("login ok: username={}, role={}", singleUser.getUsername(), singleUser.getRole());
        return new LoginResponse(token, "Bearer", jwtService.accessTtlSeconds(),
                new LoginResponse.UserView(singleUser.getUsername(), singleUser.getDisplayName(), singleUser.getRole()));
    }

    private boolean constantTimeEquals(String expected, String actual) {
        if (actual == null) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }
}
