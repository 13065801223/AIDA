package com.aida.skill.api;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.rbac.PermissionCode;
import com.aida.skill.service.SkillService;
import com.aida.skill.store.SkillEntity;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Map;

/**
 * 技能管理（M5-P2）：上传、编辑、启停、软删、全文预览。
 *
 * <p>不做按角色限制：技能是纯文本，最坏结果是"模型照着一份坏手册干活"，
 * 而真正动手的每一步仍要过权限判定。MCP 不同——它会在机器上起进程。</p>
 */
@Tag(name = "技能")
@RestController
@RequestMapping("/api/v1/skills")
@PreAuthorize("hasAuthority('" + PermissionCode.SKILL_READ + "')")
public class SkillController {

    private final SkillService service;

    public SkillController(SkillService service) {
        this.service = service;
    }

    @Operation(summary = "技能列表")
    @GetMapping
    public Result<List<Map<String, Object>>> list(Authentication authentication) {
        return Result.ok(service.list(user(authentication)).stream().map(service::toView).toList());
    }

    @Operation(summary = "技能全文（编辑用）")
    @GetMapping("/{id}")
    public Result<Map<String, Object>> detail(@PathVariable String id, Authentication authentication) {
        return Result.ok(service.full(user(authentication), id));
    }

    @Operation(summary = "上传技能（正文 + 可选脚本）")
    @PostMapping
    @PreAuthorize("hasAuthority('" + PermissionCode.SKILL_WRITE + "')")
    public Result<Map<String, Object>> create(@Valid @RequestBody SkillRequest request,
                                              Authentication authentication) {
        SkillEntity entity = service.create(user(authentication), request.toDraft());
        return Result.ok(service.toView(entity));
    }

    @Operation(summary = "编辑技能（version 自增，agent 会据此重写落盘文件）")
    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('" + PermissionCode.SKILL_WRITE + "')")
    public Result<Map<String, Object>> update(@PathVariable String id,
                                              @Valid @RequestBody SkillRequest request,
                                              Authentication authentication) {
        return Result.ok(service.toView(service.update(user(authentication), id, request.toDraft())));
    }

    @Operation(summary = "启用/停用")
    @PutMapping("/{id}/enabled")
    @PreAuthorize("hasAuthority('" + PermissionCode.SKILL_WRITE + "')")
    public Result<Map<String, Object>> setEnabled(@PathVariable String id,
                                                  @RequestBody EnabledRequest request,
                                                  Authentication authentication) {
        return Result.ok(service.toView(
                service.setEnabled(user(authentication), id, Boolean.TRUE.equals(request.enabled()))));
    }

    @Operation(summary = "删除技能（软删）")
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('" + PermissionCode.SKILL_WRITE + "')")
    public Result<Void> delete(@PathVariable String id, Authentication authentication) {
        String userId = user(authentication);
        service.remove(userId, id, userId);
        return Result.ok(null);
    }

    private String user(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return String.valueOf(authentication.getName());
    }

    public record SkillRequest(
            @Size(max = 64) String name,
            @Size(max = 500) String description,
            @Size(max = 60000) String content,
            @Size(max = 20) List<Map<String, String>> files,
            Boolean enabled
    ) {
        SkillService.SkillDraft toDraft() {
            return new SkillService.SkillDraft(name, description, content, files, enabled);
        }
    }

    public record EnabledRequest(Boolean enabled) {
    }
}
