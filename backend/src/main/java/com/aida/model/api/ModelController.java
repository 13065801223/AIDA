package com.aida.model.api;

import com.aida.common.Result;
import com.aida.model.api.dto.ModelRequest;
import com.aida.model.api.dto.ModelView;
import com.aida.model.service.ModelProviderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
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

import java.util.List;

/**
 * 模型配置接口（SPEC §5.1 {@code GET/PUT /api/v1/models}）。
 *
 * <p>key 只写不读：所有响应里的 {@code apiKeyMasked} 都是 {@code sk-****abcd}。</p>
 */
@Tag(name = "模型配置")
@RestController
@RequestMapping("/api/v1/models")
public class ModelController {

    private final ModelProviderService service;

    public ModelController(ModelProviderService service) {
        this.service = service;
    }

    @Operation(summary = "模型配置列表（密钥已脱敏）")
    @GetMapping
    public Result<List<ModelView>> list() {
        return Result.ok(service.listAll().stream().map(service::toView).toList());
    }

    @Operation(summary = "新建模型配置")
    @PostMapping
    @PreAuthorize("hasAnyRole('ADMIN')")
    public Result<ModelView> create(@Valid @RequestBody ModelRequest request) {
        return Result.ok(service.toView(service.create(request)));
    }

    @Operation(summary = "更新模型配置（apiKey 为空表示不修改）")
    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN')")
    public Result<ModelView> update(@PathVariable String id, @Valid @RequestBody ModelRequest request) {
        return Result.ok(service.toView(service.update(id, request)));
    }

    @Operation(summary = "删除模型配置（软删）")
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN')")
    public Result<Void> delete(@PathVariable String id, Authentication authentication) {
        service.delete(id, authentication == null ? null : authentication.getName());
        return Result.ok(null);
    }
}
