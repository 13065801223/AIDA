package com.aida.auth;

import com.aida.auth.dto.LoginRequest;
import com.aida.auth.dto.LoginResponse;
import com.aida.auth.store.SysUserEntity;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.rbac.PermissionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;

@Tag(name = "认证")
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;
    private final UserDirectory users;
    private final PermissionService permissions;

    public AuthController(AuthService authService, UserDirectory users, PermissionService permissions) {
        this.authService = authService;
        this.users = users;
        this.permissions = permissions;
    }

    @Operation(summary = "登录，签发 access token（config=单用户 / db=多用户）")
    @PostMapping("/login")
    public Result<LoginResponse> login(@Valid @RequestBody LoginRequest request, HttpServletRequest http) {
        return Result.ok(authService.login(request, clientIp(http)));
    }

    /**
     * 当前登录者：身份 + 权限点清单。
     *
     * <p>前端用它决定"哪些入口要显示"——但**不靠它做安全**：所有接口自己会判
     * （{@code @PreAuthorize} + 归属校验），前端隐藏只是少点误导。</p>
     */
    @Operation(summary = "当前登录者与权限点")
    @GetMapping("/me")
    public Result<MeView> me(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        String userId = String.valueOf(authentication.getName());
        SysUserEntity user = users.requireById(userId);
        Set<String> codes = permissions.permissionsOf(user.getRole());
        return Result.ok(new MeView(userId, user.getUsername(), user.getDisplayName(), user.getRole(),
                List.copyOf(codes), authService.multiUser()));
    }

    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            return (comma > 0 ? forwarded.substring(0, comma) : forwarded).trim();
        }
        String real = request.getHeader("X-Real-IP");
        return real != null && !real.isBlank() ? real.trim() : request.getRemoteAddr();
    }

    public record MeView(String userId, String username, String displayName, String role,
                         List<String> permissions, boolean multiUser) {
    }
}
