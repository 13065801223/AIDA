package com.aida.channel.api;

import com.aida.channel.domain.ChannelType;
import com.aida.channel.service.ChannelIngressService;
import com.aida.channel.service.ChannelMessageService;
import com.aida.channel.store.ChannelMessageEntity;
import com.aida.common.Result;
import com.aida.common.TraceIdHolder;
import com.aida.run.service.RunService;
import com.aida.taskbus.TaskBus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * IM 入口的内部接口（agent 的 ACP Server 调用，OpenClaw 不直接访问）。
 *
 * <p>整段路径受 {@code InternalAuthFilter} 保护：只认 X-Internal-Token + 回环来源。</p>
 */
@Tag(name = "内部-IM 入口")
@RestController
@RequestMapping("/internal/v1/im")
public class InternalImController {

    private final ChannelIngressService ingress;
    private final ChannelMessageService messages;
    private final RunService runService;
    private final com.aida.channel.service.ChannelAccountService accounts;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final com.aida.config.AidaProperties props;
    private final com.aida.channel.service.ChannelOtpService otps;
    private final TaskBus taskBus;
    private final com.aida.permission.store.ToolCallMapper toolCallMapper;

    public InternalImController(ChannelIngressService ingress, ChannelMessageService messages,
                                RunService runService,
                                com.aida.channel.service.ChannelAccountService accounts,
                                org.springframework.jdbc.core.JdbcTemplate jdbc,
                                com.aida.config.AidaProperties props,
                                com.aida.channel.service.ChannelOtpService otps,
                                TaskBus taskBus,
                                com.aida.permission.store.ToolCallMapper toolCallMapper) {
        this.ingress = ingress;
        this.messages = messages;
        this.runService = runService;
        this.accounts = accounts;
        this.jdbc = jdbc;
        this.props = props;
        this.otps = otps;
        this.taskBus = taskBus;
        this.toolCallMapper = toolCallMapper;
    }

    @Operation(summary = "接收一条远程指令（白名单/去重/限频/口令都在内部完成）")
    @PostMapping("/inbound")
    public Result<ChannelIngressService.InboundResult> inbound(@Valid @RequestBody InboundRequest request) {
        return Result.ok(ingress.inbound(new ChannelIngressService.InboundCommand(
                request.channel(), request.accountId(), request.peerId(),
                request.msgId(), request.clientMsgId(), request.text())));
    }

    /**
     * 运行态自检：E2E 和运维都靠它确认"当前到底是哪个 TaskBus、入口开没开"，
     * 免得靠猜环境变量。不返回任何密钥。
     */
    @Operation(summary = "IM 入口运行态（TaskBus 实现、入口开关）")
    @GetMapping("/status")
    public Result<StatusView> status() {
        return Result.ok(new StatusView(props.getChannel().isEnabled(),
                taskBus.getClass().getSimpleName(),
                props.getChannel().getRateLimitPerMinute(),
                props.getChannel().getOutboundChunkSize()));
    }

    public record StatusView(boolean channelEnabled, String taskBus, int rateLimitPerMinute,
                             int outboundChunkSize) {
    }

    /**
     * 该 run 实际执行过的工具（E2E 与排障都靠它确认"真执行了"）。
     *
     * <p>为什么不读事件流：SSE 只保证"订阅那一刻之后"的实时性，run 结束过快时
     * 拿不到完整的 tool.start 序列；工具记录在 {@code tool_call} 表里是终态，更适合断言。</p>
     */
    @Operation(summary = "查 run 执行过的工具（内部口，E2E 断言用）")
    @GetMapping("/runs/{runId}/tools")
    public Result<java.util.List<ToolBrief>> tools(@PathVariable String runId) {
        var rows = toolCallMapper.selectList(
                com.baomidou.mybatisplus.core.toolkit.Wrappers.<com.aida.permission.store.ToolCallEntity>lambdaQuery()
                        .eq(com.aida.permission.store.ToolCallEntity::getRunId, runId)
                        .orderByAsc(com.aida.permission.store.ToolCallEntity::getCreatedAt));
        return Result.ok(rows.stream()
                .map(row -> new ToolBrief(row.getToolName(), row.getLevel(), row.getDecision(), row.getStatus()))
                .toList());
    }

    public record ToolBrief(String tool, String level, String decision, String status) {
    }

    @Operation(summary = "查消息状态（拿到 TaskBus 起好的 runId）")
    @GetMapping("/messages/{id}")
    public Result<MessageView> message(@PathVariable String id) {
        ChannelMessageEntity entity = messages.require(id);
        return Result.ok(new MessageView(entity.getId(), entity.getStatus(), entity.getSessionId(),
                entity.getRunId(), entity.getErrorCode()));
    }

    @Operation(summary = "订阅 run 事件流（ACP Server 用，鉴权走内部令牌）")
    @GetMapping(value = "/runs/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String runId,
                             @RequestParam(value = "after", required = false) Long after) {
        return runService.subscribe(runId, after == null ? 0L : after, TraceIdHolder.current());
    }

    @Operation(summary = "取消 run（ACP 的 session/cancel 映射到这里）")
    @PostMapping("/runs/{runId}/cancel")
    public Result<Void> cancel(@PathVariable String runId) {
        runService.cancel(runId);
        return Result.ok(null);
    }

    /**
     * 白名单初始化（内部口）。
     *
     * <p>为什么需要它：渠道页的登记接口要 JWT，而首次配置和 E2E 都在没有登录态的地方发生。
     * 这里只允许内部令牌调用，且 userId 缺省取第一个 ACTIVE 用户（单用户产品）。</p>
     */
    @Operation(summary = "登记白名单（内部 bootstrap，单用户取第一个 ACTIVE 用户）")
    @PostMapping("/bootstrap")
    public Result<BootstrapView> bootstrap(@Valid @RequestBody BootstrapRequest request) {
        String userId = resolveOwner(request.userId());
        if (!ownerExists(userId)) {
            // 配置里给的是用户名（单用户/桌面形态），多用户模式下要换成 ULID。
            // 注意：桌面版首次初始化时用户名由用户自己定，配置里的 "aida" 往往不存在，
            // 不能因为它"非空"就直接用——那会把白名单挂到一个不存在的账号上。
            userId = resolveOwner(props.getAuth().getSingleUser().getUsername());
        }
        if (!ownerExists(userId)) {
            userId = jdbc.queryForList("SELECT user_id FROM chat_session WHERE user_id IS NOT NULL "
                            + "AND del_status = 0 ORDER BY created_at DESC LIMIT 1", String.class).stream()
                    .findFirst().map(this::resolveOwner).orElse(null);
        }
        if (!ownerExists(userId)) {
            userId = jdbc.queryForList("SELECT id FROM sys_user WHERE status = 'ACTIVE' "
                            + "AND del_status = 0 ORDER BY created_at LIMIT 1", String.class).stream()
                    .findFirst().orElse(null);
        }
        if (!ownerExists(userId)) {
            return Result.fail(com.aida.common.ErrorCode.BAD_REQUEST);
        }
        var account = accounts.register(userId, ChannelType.parse(request.channel()).name(),
                request.externalId(), request.displayName());
        return Result.ok(new BootstrapView(account.getId(), userId, account.getChannel(),
                account.getExternalId()));
    }

    /**
     * 把"可能是用户名"的值解析成 {@code sys_user.id}。
     *
     * <p>顺序：已是有效 id → 原样返回；是用户名 → 换成 id；
     * 两者都不是（桌面版还没建库账号）→ 原样返回，保持单用户一致性。</p>
     */
    /** 候选值必须真的是 sys_user.id，否则当作用户名继续解析。 */
    private boolean ownerExists(String candidate) {
        return candidate != null && !candidate.isBlank()
                && !jdbc.queryForList("SELECT id FROM sys_user WHERE id = ? AND del_status = 0 LIMIT 1",
                String.class, candidate).isEmpty();
    }

    private String resolveOwner(String raw) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        if (!jdbc.queryForList("SELECT id FROM sys_user WHERE id = ? AND del_status = 0 LIMIT 1",
                String.class, raw).isEmpty()) {
            return raw;
        }
        java.util.List<String> byName = jdbc.queryForList(
                "SELECT id FROM sys_user WHERE username = ? AND del_status = 0 LIMIT 1", String.class, raw);
        return byName.isEmpty() ? raw : byName.get(0);
    }

    public record BootstrapRequest(@NotBlank String channel, @NotBlank String externalId,
                                   String displayName, String userId) {
    }

    public record BootstrapView(String id, String userId, String channel, String externalId) {
    }

    /** 内部设置 PIN：渠道页要 JWT，E2E 与首次配置需要一条免登录通道。 */
    @Operation(summary = "设置审批 PIN（内部口）")
    @PutMapping("/accounts/{id}/pin")
    public Result<Void> setPin(@PathVariable String id, @Valid @RequestBody PinRequest request) {
        accounts.setPin(id, request.pin(), null);
        return Result.ok(null);
    }

    @Operation(summary = "查当前 peer 的待处理口令（排障 / E2E 用）")
    @GetMapping("/otp/pending")
    public Result<OtpView> pendingOtp(@RequestParam String channel, @RequestParam String peer) {
        var otp = otps.findPending(channel, peer);
        return Result.ok(otp == null ? null
                : new OtpView(otp.getId(), otp.getStatus(), otp.getApprovalId(), otp.getRunId(),
                otp.getAttempts(), otp.getExpiresAt() == null ? 0
                : otp.getExpiresAt().toInstant(java.time.ZoneOffset.UTC).toEpochMilli()));
    }

    public record PinRequest(@NotBlank String pin) {
    }

    public record OtpView(String id, String status, String approvalId, String runId,
                          int attempts, long expiresAt) {
    }

    public record InboundRequest(
            @NotBlank String channel,
            String accountId,
            @NotBlank String peerId,
            String msgId,
            String clientMsgId,
            @NotBlank String text
    ) {
    }

    public record MessageView(String id, String status, String sessionId, String runId, Integer errorCode) {
    }
}
