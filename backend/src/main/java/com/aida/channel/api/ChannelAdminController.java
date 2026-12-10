package com.aida.channel.api;

import com.aida.channel.domain.ChannelType;
import com.aida.channel.service.ChannelAccountService;
import com.aida.channel.service.ChannelMessageService;
import com.aida.channel.service.OpenClawBridgeService;
import com.aida.channel.store.ChannelAccountEntity;
import com.aida.channel.store.ChannelMessageEntity;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.rbac.PermissionCode;
import com.aida.config.AidaProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

/**
 * 渠道管理（前端渠道页）。
 *
 * <p>状态探测是"尽力而为"：OpenClaw 是可选 sidecar，探测失败只影响页面上的一个灯，
 * 不影响聊天、工具、审批任何主流程。</p>
 */
@Tag(name = "渠道")
@RestController
@RequestMapping("/api/v1/channels")
@PreAuthorize("hasAuthority('" + PermissionCode.CHANNEL_READ + "')")
public class ChannelAdminController {

    private static final Logger log = LoggerFactory.getLogger(ChannelAdminController.class);

    private final AidaProperties props;
    private final ChannelAccountService accounts;
    private final ChannelMessageService messages;
    private final OpenClawBridgeService openclaw;

    public ChannelAdminController(AidaProperties props, ChannelAccountService accounts,
                                  ChannelMessageService messages,
                                  OpenClawBridgeService openclaw) {
        this.props = props;
        this.accounts = accounts;
        this.messages = messages;
        this.openclaw = openclaw;
    }

    @Operation(summary = "OpenClaw 接入状态（state 目录/是否已写配置/peer 预览）")
    @GetMapping("/openclaw/status")
    public Result<OpenClawBridgeService.OpenClawStatus> openclawStatus(
            @RequestParam(required = false) String stateDir) {
        return Result.ok(openclaw.status(stateDir));
    }

    @Operation(summary = "写入/备份 OpenClaw 接入配置（aida-acp.cmd）")
    @PostMapping("/openclaw/configure")
    @PreAuthorize("hasAuthority('" + PermissionCode.CHANNEL_WRITE + "')")
    public Result<OpenClawBridgeService.ConfigureResult> configureOpenclaw(
            @RequestBody OpenClawBridgeService.ConfigureRequest request) {
        return Result.ok(openclaw.configure(request == null
                ? new OpenClawBridgeService.ConfigureRequest(null, null, null) : request));
    }

    @Operation(summary = "启动 OpenClaw Gateway（只运行配置指定的脚本）")
    @PostMapping("/openclaw/start")
    @PreAuthorize("hasAuthority('" + PermissionCode.CHANNEL_WRITE + "')")
    public Result<Boolean> startOpenclaw(@RequestBody(required = false) OpenClawBridgeService.ConfigureRequest request) {
        return Result.ok(openclaw.startGateway(request == null ? null : request.stateDir()));
    }

    @Operation(summary = "渠道总状态（含 OpenClaw 可达性，失败只降级不报错）")
    @GetMapping("/status")
    public Result<StatusView> status() {
        String gateway = probeGateway();
        return Result.ok(new StatusView(
                props.getChannel().isEnabled(),
                props.getChannel().getDisplayName(),
                gateway,
                props.getChannel().getGatewayUrl(),
                props.getChannel().getRateLimitPerMinute(),
                props.getChannel().getOutboundChunkSize()));
    }

    @Operation(summary = "最近消息")
    @GetMapping("/messages")
    public Result<List<MessageView>> messages(@RequestParam(required = false) String channel,
                                              @RequestParam(defaultValue = "50") int limit,
                                              Authentication authentication) {
        List<MessageView> list = messages.recent(channel, limit, userId(authentication))
                .stream().map(this::toView).toList();
        return Result.ok(list);
    }

    @Operation(summary = "白名单列表（只看自己的）")
    @GetMapping("/accounts")
    public Result<List<AccountView>> accounts(Authentication authentication) {
        // 白名单行带 user_id：一个 peer 绑定到哪个账号，消息就进哪个账号的会话。
        // 因此列表必须按登录用户过滤——否则每个用户都能看到别人的 wxid / QQ openid，
        // 等于把"谁在这台机器上有指挥权"公开了。
        return Result.ok(accounts.list(userId(authentication)).stream().map(this::toView).toList());
    }

    @Operation(summary = "登记白名单（只认自己的 wxid / QQ openid）")
    @PostMapping("/accounts")
    public Result<AccountView> register(@Valid @RequestBody RegisterRequest request,
                                        Authentication authentication) {
        String user = userId(authentication);
        if (user.isBlank()) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "未登录不能绑定渠道账号");
        }
        ChannelType type = ChannelType.parse(request.channel());
        return Result.ok(toView(accounts.register(user, type.name(), request.externalId(),
                request.displayName())));
    }

    @Operation(summary = "设置/重置审批 PIN（6 位数字，只写不读）")
    @PutMapping("/accounts/{id}/pin")
    public Result<Void> setPin(@PathVariable String id, @Valid @RequestBody PinRequest request,
                               Authentication authentication) {
        accounts.setPin(id, request.pin(), userId(authentication));
        return Result.ok(null);
    }

    @Operation(summary = "设置通道审批策略（STRICT=口令 / TRUSTED=自动批准 / READONLY=拒绝 CONFIRM）")
    @PutMapping("/accounts/{id}/permission")
    public Result<AccountView> setPermission(@PathVariable String id,
                                             @Valid @RequestBody PermissionRequest request,
                                             Authentication authentication) {
        ChannelAccountEntity row = accounts.setPermissionMode(id, request.mode(), userId(authentication));
        return Result.ok(toView(row));
    }

    @Operation(summary = "移除白名单（软删：解除这个人对这台电脑的指挥权）")
    @DeleteMapping("/accounts/{id}")
    public Result<Void> remove(@PathVariable String id, Authentication authentication) {
        accounts.remove(id, userId(authentication));
        return Result.ok(null);
    }

    // ------------------------------------------------------------------ 内部

    private String probeGateway() {
        if (!props.getChannel().isEnabled()) {
            return "DISABLED";
        }
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(props.getChannel().getGatewayProbeTimeoutMs()))
                    .build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(props.getChannel().getGatewayUrl()))
                    .timeout(Duration.ofMillis(props.getChannel().getGatewayProbeTimeoutMs()))
                    .GET().build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() < 500 ? "UP" : "DOWN";
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return "DOWN";
        } catch (Exception ex) {
            log.debug("OpenClaw 探测失败（可忽略）：{}", ex.toString());
            return "DOWN";
        }
    }

    /** 当前登录者（JWT subject = sys_user.id）。 */
    private static String userId(Authentication authentication) {
        return authentication == null ? "" : String.valueOf(authentication.getName());
    }

    private AccountView toView(ChannelAccountEntity entity) {
        return new AccountView(entity.getId(), entity.getChannel(), entity.getExternalId(),
                entity.getDisplayName(), entity.getPinHash() != null && !entity.getPinHash().isBlank(),
                Boolean.TRUE.equals(entity.getEnabled()), accounts.modeOf(entity),
                entity.getCreatedAt());
    }

    private MessageView toView(ChannelMessageEntity entity) {
        String content = entity.getContent();
        if (content != null && content.length() > 120) {
            content = content.substring(0, 120) + "…";
        }
        return new MessageView(entity.getId(), entity.getChannel(), entity.getPeerId(),
                entity.getDirection(), entity.getStatus(), content, entity.getRunId(),
                entity.getCreatedAt());
    }

    public record StatusView(boolean enabled, String displayName, String gatewayStatus,
                             String gatewayUrl, int rateLimitPerMinute, int chunkSize) {
    }

    public record MessageView(String id, String channel, String peerId, String direction,
                              String status, String preview, String runId, Object createdAt) {
    }

    public record AccountView(String id, String channel, String externalId, String displayName,
                              boolean pinSet, boolean enabled, String permissionMode,
                              Object createdAt) {
    }

    public record PermissionRequest(@NotBlank String mode) {
    }

    public record RegisterRequest(@NotBlank String channel, @NotBlank String externalId,
                                  String displayName) {
    }

    public record PinRequest(@NotBlank String pin) {
    }
}
