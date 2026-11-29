package com.aida.model.api;

import com.aida.common.Result;
import com.aida.rbac.PermissionCode;
import com.aida.model.api.dto.ModelRequest;
import com.aida.model.api.dto.ModelView;
import com.aida.model.service.ModelProviderService;
import com.aida.model.service.VisionProbeService;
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
@PreAuthorize("hasAuthority('" + PermissionCode.MODEL_READ + "')")
public class ModelController {

    private final ModelProviderService service;
    private final VisionProbeService visionProbe;

    public ModelController(ModelProviderService service, VisionProbeService visionProbe) {
        this.service = service;
        this.visionProbe = visionProbe;
    }

    @Operation(summary = "模型配置列表（密钥已脱敏）")
    @GetMapping
    public Result<List<ModelView>> list() {
        return Result.ok(service.listAll().stream().map(service::toView).toList());
    }

    @Operation(summary = "新建模型配置")
    @PostMapping
    @PreAuthorize("hasAuthority('" + PermissionCode.MODEL_WRITE + "')")
    public Result<ModelView> create(@Valid @RequestBody ModelRequest request) {
        return Result.ok(service.toView(service.create(request)));
    }

    @Operation(summary = "更新模型配置（apiKey 为空表示不修改）")
    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('" + PermissionCode.MODEL_WRITE + "')")
    public Result<ModelView> update(@PathVariable String id, @Valid @RequestBody ModelRequest request) {
        return Result.ok(service.toView(service.update(id, request)));
    }

    /**
     * 把某个模型设为"当前对话使用"（聊天框下方的下拉调这里）。
     *
     * <p>为什么单独一个接口：{@code PUT /models/{id}} 要求 name/baseUrl/model 全量回传，
     * 前端为了切一个默认还得先把整行读出来再拼回去，任何字段遗漏都会变成一次误改。</p>
     *
     * <p>切换后顺手探一次图片能力：用户换模型通常就是为了换能力，
     * 让他再等一次"未确认"没有意义。</p>
     */
    @Operation(summary = "切换当前对话模型")
    @PostMapping("/{id}/activate")
    @PreAuthorize("hasAuthority('" + PermissionCode.MODEL_WRITE + "')")
    public Result<ModelProviderService.ActiveModel> activate(@PathVariable String id) {
        service.activate(id);
        ModelProviderService.ActiveModel active = service.activeModel();
        if (active != null && active.visionState() == null) {
            visionProbe.probeIfNeeded(active.id(), null, active.model());
            active = service.activeModel();
        }
        return Result.ok(active);
    }

    /**
     * 删除模型配置（软删，可在数据库恢复；列表接口自动过滤）。
     *
     * <p>删完如果当前默认被删掉了，{@code resolveForRun} 会退化成"第一个启用的 chat 模型"，
     * 不会让聊天直接不可用。</p>
     */
    @Operation(summary = "删除模型配置（软删）")
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('" + PermissionCode.MODEL_WRITE + "')")
    public Result<Void> delete(@PathVariable String id, Authentication authentication) {
        service.delete(id, authentication == null ? null : authentication.getName());
        return Result.ok(null);
    }

    /**
     * 当前生效模型的展示信息（M3.5 P3）：前端据此决定图片入口是否可用。
     *
     * <p>不返回密钥、不需要 ADMIN：任何能聊天的人都该知道"这个模型看不看得懂图"。</p>
     *
     * <p>能力未知时会**顺手探一次**（12 token 级别的小请求，结果写入 extra）：
     * 用户把模型换成多模态之后，不需要任何额外动作就能发图。</p>
     */
    @Operation(summary = "当前生效模型（含 vision 能力，未知时自动探测）")
    @GetMapping("/active")
    public Result<ModelProviderService.ActiveModel> active() {
        ModelProviderService.ActiveModel active = service.activeModel();
        if (active == null) {
            return Result.ok(null);
        }
        if (active.visionState() == null) {
            visionProbe.probeIfNeeded(active.id(), null, active.model());
            active = service.activeModel();
        }
        return Result.ok(active);
    }

    /**
     * 主动探测图片能力（设置页"检测"按钮）。
     *
     * <p>结论明确才写库：连不上/401/限流都只返回 UNKNOWN，不动已有标记。</p>
     */
    @Operation(summary = "探测模型图片能力")
    @PostMapping("/{id}/probe")
    @PreAuthorize("hasAuthority('" + PermissionCode.MODEL_WRITE + "')")
    public Result<VisionProbeService.Result> probe(@PathVariable String id) {
        return Result.ok(visionProbe.probeAndSave(id));
    }

    /**
     * 记录能力探测结论（P-1 探针 / 设置页手工标记）。
     *
     * <p>为什么不让探针直接写库：探针在仓库外、凭证只在命令行，直连数据库就把
     * 数据库口令也拖进了"外部脚本"。走这里，它只需要一个管理员 token。</p>
     */
    @Operation(summary = "记录模型能力（vision 三态）")
    @PostMapping("/{id}/capability")
    @PreAuthorize("hasAuthority('" + PermissionCode.MODEL_WRITE + "')")
    public Result<ModelView> capability(@PathVariable String id, @RequestBody CapabilityRequest request) {
        return Result.ok(service.toView(service.updateCapability(id, request == null ? null : request.vision())));
    }

    public record CapabilityRequest(String vision) {
    }
}
