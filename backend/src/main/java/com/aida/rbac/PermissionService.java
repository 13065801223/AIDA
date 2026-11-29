package com.aida.rbac;

import com.aida.rbac.store.SysPermissionEntity;
import com.aida.rbac.store.SysPermissionMapper;
import com.aida.rbac.store.SysRolePermissionEntity;
import com.aida.rbac.store.SysRolePermissionMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 角色 → 权限点的解析与缓存。
 *
 * <p>为什么不放进 JWT：权限点写进令牌后，管理员改一次角色要等令牌过期（15 分钟）
 * 才生效；而"停用一个账号"是安全操作，越早生效越好。这里放在内存缓存里，
 * 默认 30 秒刷新一次，改角色时主动 {@link #invalidate()}，代价是每 30 秒一次
 * 全表查询（几十行）。</p>
 *
 * <p>缓存读失败时**不回落成空集**：空集会让所有 ADMIN 突然 403，等于把系统锁死；
 * 正确做法是继续用上一次成功的快照（没有快照时才是空集，此时确实还没初始化）。</p>
 */
@Service
public class PermissionService {

    private static final Logger log = LoggerFactory.getLogger(PermissionService.class);

    /** 刷新间隔：改角色会主动 invalidate，这里只是兜底（多实例部署时靠它收敛）。 */
    private static final long REFRESH_MS = 30_000L;

    private final SysRolePermissionMapper rolePermissions;
    private final SysPermissionMapper permissions;

    private final Map<String, Set<String>> cache = new ConcurrentHashMap<>();
    private volatile long loadedAt = 0L;

    public PermissionService(SysRolePermissionMapper rolePermissions, SysPermissionMapper permissions) {
        this.rolePermissions = rolePermissions;
        this.permissions = permissions;
    }

    /** 角色对应的权限点集合；未知角色返回空集（= 只能访问"仅需登录"的接口）。 */
    public Set<String> permissionsOf(String role) {
        if (role == null || role.isBlank()) {
            return Set.of();
        }
        ensureFresh();
        return cache.getOrDefault(role.toUpperCase(Locale.ROOT), Set.of());
    }

    public boolean has(String role, String code) {
        return permissionsOf(role).contains(code);
    }

    /** 角色矩阵（界面展示 + 排障用）：role → codes。 */
    public Map<String, Set<String>> matrix() {
        ensureFresh();
        return new LinkedHashMap<>(cache);
    }

    /** 全部权限点（按 module 分组由前端做，这里只按 code 排序）。 */
    public List<SysPermissionEntity> catalog() {
        return permissions.selectList(Wrappers.<SysPermissionEntity>lambdaQuery()
                .orderByAsc(SysPermissionEntity::getModule)
                .orderByAsc(SysPermissionEntity::getCode));
    }

    public void invalidate() {
        loadedAt = 0L;
    }

    private void ensureFresh() {
        long now = System.currentTimeMillis();
        if (now - loadedAt < REFRESH_MS && !cache.isEmpty()) {
            return;
        }
        synchronized (this) {
            if (System.currentTimeMillis() - loadedAt < REFRESH_MS && !cache.isEmpty()) {
                return;
            }
            reload();
        }
    }

    private void reload() {
        List<SysRolePermissionEntity> rows;
        try {
            rows = rolePermissions.selectList(null);
        } catch (RuntimeException ex) {
            // 库还没迁完 / 短暂不可用：保留旧快照，别把在线用户全部踢成 403
            log.warn("角色权限加载失败，沿用上一次快照（{} 个角色）：{}", cache.size(), ex.toString());
            loadedAt = System.currentTimeMillis();
            return;
        }
        Map<String, Set<String>> fresh = new LinkedHashMap<>();
        for (SysRolePermissionEntity row : rows) {
            String role = row.getRole() == null ? "" : row.getRole().toUpperCase(Locale.ROOT);
            String code = row.getPermissionCode();
            if (role.isBlank() || code == null || code.isBlank()) {
                continue;
            }
            fresh.computeIfAbsent(role, key -> new LinkedHashSet<>()).add(code);
        }
        cache.clear();
        fresh.forEach((role, codes) -> cache.put(role, Set.copyOf(new ArrayList<>(codes))));
        loadedAt = System.currentTimeMillis();
        if (log.isDebugEnabled()) {
            log.debug("角色权限已刷新：{}", fresh.keySet());
        }
    }
}
