package com.aida.rbac.api;

import com.aida.common.Result;
import com.aida.rbac.PermissionCode;
import com.aida.rbac.PermissionService;
import com.aida.rbac.store.SysPermissionEntity;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 权限矩阵（只读）：界面展示"哪个角色能做什么"，也是排障第一站——
 * 用户报"403"时先看这里有没有对应 code，比翻代码快。
 */
@Tag(name = "权限矩阵")
@RestController
@RequestMapping("/api/v1/rbac")
public class RbacController {

    private final PermissionService permissions;

    public RbacController(PermissionService permissions) {
        this.permissions = permissions;
    }

    @Operation(summary = "权限点清单 + 角色矩阵")
    @GetMapping("/matrix")
    @PreAuthorize("hasAuthority('" + PermissionCode.PERMISSION_READ + "')")
    public Result<MatrixView> matrix() {
        List<PermissionView> catalog = new ArrayList<>();
        for (SysPermissionEntity row : permissions.catalog()) {
            catalog.add(new PermissionView(row.getCode(), row.getName(), row.getModule()));
        }
        Map<String, List<String>> roles = new LinkedHashMap<>();
        permissions.matrix().forEach((role, codes) -> roles.put(role, List.copyOf(codes)));
        return Result.ok(new MatrixView(catalog, roles));
    }

    public record PermissionView(String code, String name, String module) {
    }

    public record MatrixView(List<PermissionView> permissions, Map<String, List<String>> roles) {
    }
}
