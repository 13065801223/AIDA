package com.aida.auth.api;

import com.aida.auth.AuthService;
import com.aida.auth.DeviceTokenService;
import com.aida.auth.UserDirectory;
import com.aida.auth.store.SysUserEntity;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.common.audit.AuditService;
import com.aida.rbac.PermissionCode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 账号管理（M5-P3）。server 版才有多账号，桌面版单用户模式下一律 409。
 *
 * <p>为什么桌面版要拒：{@code aida.auth.mode=config} 时身份来自配置文件，
 * 建了账号也没有登录入口——让接口"存在但永远用不上"比直接说清楚更糟。</p>
 */
@Tag(name = "账号管理")
@RestController
@RequestMapping("/api/v1/users")
public class UserController {

    private final UserDirectory users;
    private final AuthService authService;
    private final AuditService audit;
    private final DeviceTokenService deviceTokens;

    public UserController(UserDirectory users, AuthService authService, AuditService audit,
                          DeviceTokenService deviceTokens) {
        this.users = users;
        this.authService = authService;
        this.audit = audit;
        this.deviceTokens = deviceTokens;
    }

    @Operation(summary = "账号列表")
    @GetMapping
    @PreAuthorize("hasAuthority('" + PermissionCode.USER_READ + "')")
    public Result<List<UserView>> list(@RequestParam(defaultValue = "100") int limit) {
        requireMultiUser();
        return Result.ok(users.list(limit).stream().map(UserView::of).toList());
    }

    @Operation(summary = "新增账号")
    @PostMapping
    @PreAuthorize("hasAuthority('" + PermissionCode.USER_WRITE + "')")
    public Result<UserView> create(@Valid @RequestBody CreateUserRequest request, Authentication authentication) {
        requireMultiUser();
        SysUserEntity created = users.create(request.username(), request.password(),
                request.displayName(), request.role());
        audit.record(operator(authentication), "USER_CREATE", created.getUsername(),
                Map.of("role", created.getRole(), "targetId", created.getId()));
        return Result.ok(UserView.of(created));
    }

    @Operation(summary = "修改显示名 / 角色 / 状态")
    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('" + PermissionCode.USER_WRITE + "')")
    public Result<UserView> update(@PathVariable String id, @RequestBody UpdateUserRequest request,
                                   Authentication authentication) {
        requireMultiUser();
        SysUserEntity updated = users.update(id, operator(authentication),
                request.displayName(), request.role(), request.status());
        if (!"ACTIVE".equals(updated.getStatus())) {
            // 停用后旧设备不能再免密进来
            deviceTokens.revokeAll(id);
        }
        audit.record(operator(authentication), "USER_UPDATE", updated.getUsername(),
                Map.of("role", updated.getRole(), "status", updated.getStatus(), "targetId", id));
        return Result.ok(UserView.of(updated));
    }

    @Operation(summary = "重置密码")
    @PutMapping("/{id}/password")
    @PreAuthorize("hasAuthority('" + PermissionCode.USER_WRITE + "')")
    public Result<Void> resetPassword(@PathVariable String id, @Valid @RequestBody PasswordRequest request,
                                      Authentication authentication) {
        requireMultiUser();
        users.resetPassword(id, request.password());
        // 改密即踢掉所有"记住此设备"：否则旧凭据还能免密登录
        deviceTokens.revokeAll(id);
        // 只记"谁被重置了"，绝不记密码本身
        audit.record(operator(authentication), "USER_PASSWORD_RESET", id, Map.of());
        return Result.ok(null);
    }

    @Operation(summary = "删除账号（软删）")
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('" + PermissionCode.USER_WRITE + "')")
    public Result<Void> delete(@PathVariable String id, Authentication authentication) {
        requireMultiUser();
        users.remove(id, operator(authentication));
        deviceTokens.revokeAll(id);
        audit.record(operator(authentication), "USER_DELETE", id, Map.of());
        return Result.ok(null);
    }

    private void requireMultiUser() {
        if (!authService.multiUser()) {
            throw new BizException(ErrorCode.MULTI_USER_DISABLED);
        }
    }

    private static String operator(Authentication authentication) {
        return authentication == null ? null : String.valueOf(authentication.getName());
    }

    public record CreateUserRequest(
            @NotBlank @Size(max = 64) String username,
            @NotBlank @Size(min = 8, max = 64) String password,
            @Size(max = 64) String displayName,
            @Size(max = 16) String role) {
    }

    public record UpdateUserRequest(@Size(max = 64) String displayName,
                                    @Size(max = 16) String role,
                                    @Size(max = 16) String status) {
    }

    public record PasswordRequest(@NotBlank @Size(min = 8, max = 64) String password) {
    }

    public record UserView(String id, String username, String displayName, String role,
                           String status, LocalDateTime lastLoginAt, LocalDateTime createdAt) {

        static UserView of(SysUserEntity entity) {
            return new UserView(entity.getId(), entity.getUsername(), entity.getDisplayName(),
                    entity.getRole(), entity.getStatus(), entity.getLastLoginAt(), entity.getCreatedAt());
        }
    }
}
