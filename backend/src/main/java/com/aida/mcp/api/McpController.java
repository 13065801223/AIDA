package com.aida.mcp.api;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.rbac.PermissionCode;
import com.aida.mcp.domain.McpTemplate;
import com.aida.mcp.domain.McpTransport;
import com.aida.mcp.service.McpServerService;
import com.aida.mcp.store.McpServerEntity;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * MCP 服务管理（M5-P2）：账号级增删改查 + 测试连接 + 白名单。
 *
 * <p>为什么写得像"模型设置"：两者都是"外部服务 + 密钥 + 生效时机"，
 * 用户学会一个就会另一个；差别只在 MCP 多了"进程/传输"这一层。</p>
 *
 * <p>写操作只给 ADMIN：{@code command} 最终会变成用户机器上的一个进程，
 * 这不是普通用户该有的权限（多用户阶段更是如此）。</p>
 */
@Tag(name = "MCP 服务")
@RestController
@RequestMapping("/api/v1/mcp")
@PreAuthorize("hasAuthority('" + PermissionCode.MCP_READ + "')")
public class McpController {

    private final McpServerService service;

    public McpController(McpServerService service) {
        this.service = service;
    }

    @Operation(summary = "模板清单（界面按模板填表，避免手写 command）")
    @GetMapping("/templates")
    public Result<List<TemplateView>> templates() {
        List<TemplateView> views = new ArrayList<>();
        for (McpTemplate item : McpTemplate.values()) {
            views.add(new TemplateView(item.key(), item.displayName(), item.transport().value(),
                    item.command(), item.args(), item.url(), item.authMode().name(),
                    item.secretName(), item.description()));
        }
        return Result.ok(views);
    }

    @Operation(summary = "我的 MCP 服务（含 agent 实时运行状态）")
    @GetMapping("/servers")
    public Result<List<Map<String, Object>>> servers(Authentication authentication) {
        return Result.ok(service.overview(user(authentication)));
    }

    @Operation(summary = "新增 MCP 服务")
    @PostMapping("/servers")
    @PreAuthorize("hasAuthority('" + PermissionCode.MCP_WRITE + "')")
    public Result<Map<String, Object>> create(@Valid @RequestBody McpRequest request,
                                              Authentication authentication) {
        McpServerEntity entity = service.create(user(authentication), request.toDraft());
        return Result.ok(service.toView(entity));
    }

    @Operation(summary = "修改 MCP 服务（apiKey 不传=保持原值，传空=清空）")
    @PutMapping("/servers/{id}")
    @PreAuthorize("hasAuthority('" + PermissionCode.MCP_WRITE + "')")
    public Result<Map<String, Object>> update(@PathVariable String id,
                                              @Valid @RequestBody McpRequest request,
                                              Authentication authentication) {
        McpServerEntity entity = service.update(user(authentication), id, request.toDraft());
        return Result.ok(service.toView(entity));
    }

    @Operation(summary = "启用/停用")
    @PutMapping("/servers/{id}/enabled")
    @PreAuthorize("hasAuthority('" + PermissionCode.MCP_WRITE + "')")
    public Result<Map<String, Object>> setEnabled(@PathVariable String id,
                                                  @RequestBody EnabledRequest request,
                                                  Authentication authentication) {
        return Result.ok(service.toView(
                service.setEnabled(user(authentication), id, Boolean.TRUE.equals(request.enabled()))));
    }

    @Operation(summary = "设置免确认白名单（下一次判定立即生效）")
    @PutMapping("/servers/{id}/allow-tools")
    @PreAuthorize("hasAuthority('" + PermissionCode.MCP_WRITE + "')")
    public Result<Map<String, Object>> setAllowTools(@PathVariable String id,
                                                     @RequestBody AllowToolsRequest request,
                                                     Authentication authentication) {
        return Result.ok(service.toView(
                service.setAllowTools(user(authentication), id, request.allowTools())));
    }

    @Operation(summary = "测试连接（拉起一次临时客户端，返回工具清单）")
    @PostMapping("/servers/{id}/probe")
    @PreAuthorize("hasAuthority('" + PermissionCode.MCP_WRITE + "')")
    public Result<Map<String, Object>> probe(@PathVariable String id, Authentication authentication) {
        return Result.ok(service.probe(user(authentication), id));
    }

    @Operation(summary = "删除 MCP 服务（软删）")
    @DeleteMapping("/servers/{id}")
    @PreAuthorize("hasAuthority('" + PermissionCode.MCP_WRITE + "')")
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

    public record TemplateView(String key, String displayName, String transport, String command,
                               List<String> args, String url, String authMode, String secretName,
                               String description) {
    }

    /**
     * 新建/修改入参。{@code args} 用列表而不是 JSON 字符串：前端不必拼 JSON，
     * 后端也不必猜转义。{@code apiKey} 的三态语义见 {@code McpServerService.update}。
     */
    public record McpRequest(
            @Size(max = 100) String displayName,
            @Size(max = 32) String serverKey,
            @Size(max = 32) String templateKey,
            @Size(max = 16) String transport,
            @Size(max = 200) String command,
            List<@Size(max = 300) String> args,
            @Size(max = 500) String url,
            @Size(max = 1000) String apiKey,
            Map<String, String> env,
            Map<String, String> headers,
            @Size(max = 1000) String allowTools,
            Boolean enabled
    ) {
        McpServerService.McpDraft toDraft() {
            return new McpServerService.McpDraft(displayName, serverKey,
                    templateKey == null ? McpTemplate.CUSTOM.key() : templateKey,
                    transport == null ? null : McpTransport.parse(transport).value(),
                    command, args, url, apiKey, env, headers, allowTools, enabled);
        }
    }

    public record EnabledRequest(Boolean enabled) {
    }

    public record AllowToolsRequest(@Size(max = 1000) String allowTools) {
    }
}
