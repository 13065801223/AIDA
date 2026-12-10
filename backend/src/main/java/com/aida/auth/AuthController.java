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
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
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
    private final SetupService setup;
    private final DeviceTokenService deviceTokens;

    public AuthController(AuthService authService, UserDirectory users, PermissionService permissions,
                          SetupService setup, DeviceTokenService deviceTokens) {
        this.authService = authService;
        this.users = users;
        this.permissions = permissions;
        this.setup = setup;
        this.deviceTokens = deviceTokens;
    }

    @Operation(summary = "登录，签发 access token（config=单用户 / db=多用户）")
    @PostMapping("/login")
    public Result<LoginResponse> login(@Valid @RequestBody LoginRequest request, HttpServletRequest http) {
        return Result.ok(authService.login(request, clientIp(http), userAgent(http)));
    }

    /**
     * 本机免登录：读取 {@code {data-dir}/desktop/device.token} + 硬件指纹换 JWT。
     *
     * <p>没有凭据是**正常状态**（首次启动/退出登录过），返回 401，前端显示登录页。</p>
     */
    @Operation(summary = "用本机凭据免密登录")
    @PostMapping("/device")
    public Result<LoginResponse> device(HttpServletRequest http) {
        return Result.ok(authService.deviceLogin(clientIp(http), userAgent(http)));
    }

    @Operation(summary = "退出登录：吊销本机凭据并删除文件")
    @PostMapping("/logout")
    public Result<Void> logout(Authentication authentication) {
        String userId = authentication == null ? null : String.valueOf(authentication.getName());
        deviceTokens.revokeCurrent(userId);
        return Result.ok(null);
    }

    /**
     * 首次启动状态：库里一个账号都没有 → 前端显示"创建管理员"而不是登录框。
     *
     * <p>公开接口，只回一个布尔值，不泄露任何账号信息。</p>
     */
    @Operation(summary = "是否需要首次初始化")
    @GetMapping("/setup")
    public Result<SetupView> setupStatus() {
        return Result.ok(new SetupView(setup.required()));
    }

    @Operation(summary = "首次初始化：创建管理员并直接登录")
    @PostMapping("/setup")
    public Result<LoginResponse> setup(@Valid @RequestBody SetupRequest request, HttpServletRequest http) {
        SysUserEntity admin = setup.createAdmin(request.username(), request.password(), request.displayName());
        // 创建完直接登录：用户不用再输一遍刚设的密码
        LoginRequest login = new LoginRequest(admin.getUsername(), request.password(), true);
        return Result.ok(authService.login(login, clientIp(http), userAgent(http)));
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

    private static String userAgent(HttpServletRequest request) {
        String ua = request.getHeader("User-Agent");
        return ua == null ? "" : ua;
    }

    public record MeView(String userId, String username, String displayName, String role,
                         List<String> permissions, boolean multiUser) {
    }

    public record SetupView(boolean required) {
    }

    public record SetupRequest(
            @NotBlank(message = "用户名不能为空")
            @Size(max = 64, message = "用户名过长")
            String username,

            @NotBlank(message = "密码不能为空")
            @Size(min = 8, max = 128, message = "密码至少 8 位")
            String password,

            @Size(max = 64, message = "显示名过长")
            String displayName
    ) {
    }
}
