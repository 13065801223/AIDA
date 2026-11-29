package com.aida.auth.dto;

/**
 * 登录返回：M0 只签 access token，refresh token 见 SPEC §8.3 与 sys_refresh_token 表。
 *
 * <p>M5-P3 起 subject 是 {@code sys_user.id}，所以额外下发 {@code userId} 与
 * {@code multiUser}：前者给前端做"这条记录是不是我的"的弱判断（真正的判定在服务端），
 * 后者决定界面上要不要显示「账号管理」入口（桌面版单用户不显示）。</p>
 */
public record LoginResponse(
        String accessToken,
        String tokenType,
        long expiresIn,
        UserView user
) {

    public record UserView(String username, String displayName, String role,
                           String userId, boolean multiUser) {
    }
}
