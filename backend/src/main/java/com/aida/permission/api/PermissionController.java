package com.aida.permission.api;

import com.aida.common.Result;
import com.aida.common.Ulid;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.permission.domain.PermissionLevel;
import com.aida.permission.domain.ToolPolicy;
import com.aida.permission.service.PermissionEngine;
import com.aida.permission.store.PermRuleEntity;
import com.aida.permission.store.PermRuleMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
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
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 权限策略查看/修改（SPEC §5.1 {@code GET/PUT /api/v1/permissions/rules}）。
 *
 * <p>修改后立刻让引擎的规则缓存失效——策略是安全边界，不能等下一次重启生效。</p>
 */
@Tag(name = "权限策略")
@RestController
@RequestMapping("/api/v1")
public class PermissionController {

    private final PermRuleMapper permRuleMapper;
    private final PermissionEngine engine;
    private final SoftDeleteService softDeleteService;

    public PermissionController(PermRuleMapper permRuleMapper, PermissionEngine engine,
                                SoftDeleteService softDeleteService) {
        this.permRuleMapper = permRuleMapper;
        this.engine = engine;
        this.softDeleteService = softDeleteService;
    }

    @Operation(summary = "策略规则列表")
    @GetMapping("/permissions/rules")
    public Result<List<RuleView>> rules() {
        List<PermRuleEntity> rows = permRuleMapper.selectList(Wrappers.<PermRuleEntity>lambdaQuery()
                .orderByAsc(PermRuleEntity::getPriority));
        return Result.ok(rows.stream().map(this::toView).toList());
    }

    @Operation(summary = "更新策略规则（只允许改级别/优先级/启用状态）")
    @PutMapping("/permissions/rules/{id}")
    @PreAuthorize("hasAnyRole('ADMIN')")
    public Result<RuleView> update(@PathVariable String id, @Valid @RequestBody RuleUpdateRequest request) {
        PermRuleEntity entity = permRuleMapper.selectById(id);
        if (entity == null) {
            // 规则不存在按"参数错误"处理，不复用审批/run 的错误码
            return Result.fail(com.aida.common.ErrorCode.BAD_REQUEST);
        }
        if (request.level() != null) {
            entity.setLevel(PermissionLevel.parse(request.level(), PermissionLevel.CONFIRM).name());
        }
        if (request.priority() != null) {
            entity.setPriority(request.priority());
        }
        if (request.enabled() != null) {
            entity.setEnabled(request.enabled());
        }
        if (request.pattern() != null) {
            entity.setPattern(request.pattern());
        }
        entity.setSource("USER");
        entity.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        permRuleMapper.updateById(entity);
        engine.invalidate();
        return Result.ok(toView(entity));
    }

    @Operation(summary = "新增策略规则")
    @PostMapping("/permissions/rules")
    @PreAuthorize("hasAnyRole('ADMIN')")
    public Result<RuleView> create(@Valid @RequestBody RuleCreateRequest request) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        PermRuleEntity entity = new PermRuleEntity();
        entity.setId(Ulid.next());
        entity.setSubject(request.subject() == null || request.subject().isBlank() ? "*" : request.subject());
        entity.setToolName(request.toolName());
        entity.setPattern(request.pattern() == null ? "" : request.pattern());
        entity.setLevel(PermissionLevel.parse(request.level(), PermissionLevel.CONFIRM).name());
        entity.setEntryScope(request.entryScope() == null ? "ALL" : request.entryScope());
        entity.setPriority(request.priority() == null ? 100 : request.priority());
        entity.setEnabled(request.enabled() == null || request.enabled());
        entity.setSource("USER");
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        permRuleMapper.insert(entity);
        engine.invalidate();
        return Result.ok(toView(entity));
    }

    @Operation(summary = "删除策略规则（软删）")
    @DeleteMapping("/permissions/rules/{id}")
    @PreAuthorize("hasAnyRole('ADMIN')")
    public Result<Void> delete(@PathVariable String id, Authentication authentication) {
        softDeleteService.markDeleted(SoftDeleteTable.PERM_RULE, id,
                authentication == null ? "SYSTEM" : authentication.getName());
        engine.invalidate();
        return Result.ok(null);
    }

    @Operation(summary = "工具清单 + 当前默认策略级别")
    @GetMapping("/tools")
    public Result<List<ToolView>> tools() {
        List<ToolView> views = new ArrayList<>();
        engine.toolDefaults().forEach((name, decision) ->
                views.add(new ToolView(name, decision.level().name(), decision.reason())));
        views.sort((a, b) -> a.name().compareTo(b.name()));
        return Result.ok(views);
    }

    private RuleView toView(PermRuleEntity entity) {
        return new RuleView(entity.getId(), entity.getSubject(), entity.getToolName(), entity.getPattern(),
                entity.getLevel(), entity.getEntryScope(), entity.getPriority(),
                Boolean.TRUE.equals(entity.getEnabled()), entity.getSource());
    }

    public record RuleView(String id, String subject, String toolName, String pattern, String level,
                           String entryScope, Integer priority, boolean enabled, String source) {
    }

    public record RuleCreateRequest(@NotBlank @Size(max = 64) String toolName, String pattern,
                                    @NotBlank String level, String subject, String entryScope,
                                    Integer priority, Boolean enabled) {
    }

    public record RuleUpdateRequest(String pattern, String level, Integer priority, Boolean enabled) {
    }

    public record ToolView(String name, String level, String reason) {
        public Map<String, Object> toMap() {
            return Map.of("name", name, "level", level, "reason", reason);
        }
    }
}
