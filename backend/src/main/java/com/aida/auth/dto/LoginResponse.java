package com.aida.auth.dto;

/**
 * 登录返回：M0 只签 access token，refresh token 见 SPEC §8.3 与 sys_refresh_token 表。
 */
public record LoginResponse(
        String accessToken,
        String tokenType,
        long expiresIn,
        UserView user
) {

    public record UserView(String username, String displayName, String role) {
    }
}
