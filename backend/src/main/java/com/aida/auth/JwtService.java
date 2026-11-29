package com.aida.auth;

import com.aida.config.AidaProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;

/**
 * access token 签发与校验（HS256）。
 *
 * <p>M5-P3 起 subject 是 {@code sys_user.id}（ULID），用户名放在 {@code username} 声明里
 * 只用于展示。权限点**不进令牌**：改角色要立刻生效，而令牌有效期 15 分钟，
 * 写进令牌等于给"停用账号"留一个 15 分钟的后门（见 PermissionService 的说明）。</p>
 */
@Component
public class JwtService {

    private final SecretKey key;
    private final AidaProperties props;

    public JwtService(AidaProperties props) {
        this.props = props;
        this.key = Keys.hmacShaKeyFor(props.getSecurity().getJwtSecret().getBytes(StandardCharsets.UTF_8));
    }

    public String issueAccessToken(String userId, String username, String role) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(props.getSecurity().getAccessTtl());
        return Jwts.builder()
                .issuer(props.getSecurity().getIssuer())
                .subject(userId)
                .claim("username", username)
                .claim("role", role)
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiresAt))
                .signWith(key)
                .compact();
    }

    public long accessTtlSeconds() {
        return props.getSecurity().getAccessTtl().toSeconds();
    }

    /**
     * 校验签名与有效期，失败返回 empty，交由调用方统一处理（不抛到 MVC 外）。
     */
    public Optional<Claims> parse(String token) {
        try {
            return Optional.of(Jwts.parser()
                    .verifyWith(key)
                    .requireIssuer(props.getSecurity().getIssuer())
                    .build()
                    .parseSignedClaims(token)
                    .getPayload());
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}
