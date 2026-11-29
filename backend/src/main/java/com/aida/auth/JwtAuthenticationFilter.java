package com.aida.auth;

import com.aida.common.TraceIdHolder;
import com.aida.rbac.PermissionService;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 从 Authorization: Bearer 解析 access token，写入 SecurityContext。
 *
 * <p>M5-P3 起 principal 是 {@code sys_user.id}，权限来自"角色 → 权限点"表
 * （{@link PermissionService}，30 秒软缓存）：接口层因此可以写
 * {@code hasAuthority('model:write')}，而不是只有 ADMIN/USER 两档粗粒度判断。</p>
 *
 * <p>解析失败不直接返回 401，交给 Security 的 entryPoint 统一输出 {@code Result}。</p>
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtService jwtService;
    private final PermissionService permissions;
    private final UserDirectory users;

    public JwtAuthenticationFilter(JwtService jwtService, PermissionService permissions,
                                   UserDirectory users) {
        this.jwtService = jwtService;
        this.permissions = permissions;
        this.users = users;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (StringUtils.hasText(header) && header.startsWith(BEARER_PREFIX)) {
            String token = header.substring(BEARER_PREFIX.length()).trim();
            Optional<Claims> claims = jwtService.parse(token);
            claims.ifPresent(c -> {
                String userId = c.getSubject();
                // 旧令牌（M0–M5-2 的 subject 是用户名）在身份切换后无法映射到 userId：
                // 直接当未认证处理，让前端回登录页——比"登录着但所有资源都 403"清楚得多
                if (!StringUtils.hasText(userId) || userId.length() != 26) {
                    return;
                }
                // 角色以**库里的当前值**为准（令牌里的 role 声明只作日志参考）：
                // 否则"降级/停用"要等令牌过期才生效，那是个 15 分钟的安全窗口
                var role = users.activeRole(userId);
                if (role.isEmpty()) {
                    return;
                }
                List<GrantedAuthority> authorities = new ArrayList<>();
                authorities.add(new SimpleGrantedAuthority("ROLE_" + role.get()));
                for (String code : permissions.permissionsOf(role.get())) {
                    authorities.add(new SimpleGrantedAuthority(code));
                }
                var authentication = new UsernamePasswordAuthenticationToken(userId, null, authorities);
                authentication.setDetails(TraceIdHolder.current());
                SecurityContextHolder.getContext().setAuthentication(authentication);
            });
        }
        chain.doFilter(request, response);
    }
}
