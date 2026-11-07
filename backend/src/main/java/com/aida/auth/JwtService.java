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
 * access token 签发与校验（HS256）。refresh token 在 M1 接库后补。
 */
@Component
public class JwtService {

    private final SecretKey key;
    private final AidaProperties props;

    public JwtService(AidaProperties props) {
        this.props = props;
        this.key = Keys.hmacShaKeyFor(props.getSecurity().getJwtSecret().getBytes(StandardCharsets.UTF_8));
    }

    public String issueAccessToken(String username, String role) {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(props.getSecurity().getAccessTtl());
        return Jwts.builder()
                .issuer(props.getSecurity().getIssuer())
                .subject(username)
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
