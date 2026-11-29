package com.aida.common.audit;

import com.aida.common.Result;
import com.aida.rbac.PermissionCode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 审计日志查询（M5-P3，权限点 {@code audit:read}）。
 *
 * <p>只读、不分页删：审计表只增不删（ADR-0002 证据类）。查询一律参数化 +
 * 只做 LIMIT/OFFSET，前端拿不到任意 SQL 的能力。</p>
 *
 * <p>为什么不做"审计面板"的复杂筛选：登录、审批、工具、配置变更这四个
 * action 前缀已经能覆盖排障需求，真正的深挖应该走日志平台而不是业务页面。</p>
 */
@Tag(name = "审计日志")
@RestController
@RequestMapping("/api/v1/audit")
public class AuditController {

    private final JdbcTemplate jdbc;

    public AuditController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Operation(summary = "审计日志（按 action 前缀 / 用户过滤）")
    @GetMapping("/logs")
    @PreAuthorize("hasAuthority('" + PermissionCode.AUDIT_READ + "')")
    public Result<Map<String, Object>> logs(@RequestParam(required = false) String action,
                                            @RequestParam(required = false) String userId,
                                            @RequestParam(defaultValue = "100") int limit,
                                            @RequestParam(defaultValue = "0") int offset) {
        StringBuilder sql = new StringBuilder(
                "SELECT id, user_id, action, target, detail, ip, trace_id, created_at "
                        + "FROM audit_log WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (action != null && !action.isBlank()) {
            sql.append(" AND action LIKE ?");
            args.add(action.trim() + "%");
        }
        if (userId != null && !userId.isBlank()) {
            sql.append(" AND user_id = ?");
            args.add(userId.trim());
        }
        sql.append(" ORDER BY created_at DESC LIMIT ? OFFSET ?");
        args.add(Math.max(1, Math.min(limit, 500)));
        args.add(Math.max(0, offset));
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
        return Result.ok(Map.of("items", rows, "limit", limit, "offset", offset));
    }
}
