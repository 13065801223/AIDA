package com.aida.run.service;

import com.aida.agent.AgentClient;
import com.aida.agent.AgentEvent;
import com.aida.chat.service.AttachmentService;
import com.aida.chat.service.ConversationService;
import com.aida.chat.store.ChatAttachmentEntity;
import com.aida.chat.store.ChatMessageEntity;
import com.aida.chat.store.ChatSessionEntity;
import com.aida.common.BizException;
import com.aida.common.ClientAbort;
import com.aida.common.ErrorCode;
import com.aida.common.OwnershipGuard;
import com.aida.common.TraceIdHolder;
import com.aida.common.Ulid;
import com.aida.common.event.RunFinishedEvent;
import com.aida.config.AidaProperties;
import com.aida.internal.LocalEndpoint;
import com.aida.knowledge.service.CompactionEventService;
import com.aida.mcp.service.McpServerService;
import com.aida.model.service.ModelProviderService;
import com.aida.permission.service.ToolCallService;
import com.aida.skill.service.SkillService;
import com.aida.run.RunChannel;
import com.aida.run.RunChannelRegistry;
import com.aida.run.RunEvent;
import com.aida.run.RunRepository;
import com.aida.task.service.BgTaskService;
import com.aida.task.service.TodoService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

/**
 * 一次真实 run 的编排（M1 主干）。
 *
 * <pre>
 * POST /sessions/{id}/messages
 *   -> 会话级互斥 -> 取模型（解密） -> 快照历史 -> 落用户消息 + 建 run
 *   -> 异步向 agent 拉 SSE -> 逐条转发到 RunChannel（+ 200ms 批量落库）
 *   -> 收尾：落 assistant 消息、写 run 终态、发 run.completed/failed
 * GET /runs/{id}/events?lastEventId=
 *   -> 先按 seq 补发（run_event 表）-> 再挂实时流（内存通道）
 * </pre>
 *
 * <p>状态机只认 agent 上报的 {@code run.outcome}：不猜、不超时兜底关闭，
 * 因为"挂起等审批"和"已经跑完"在流上都表现为"连接结束"，必须由 agent 明说。</p>
 */
@Service
public class RunService {

    private static final Logger log = LoggerFactory.getLogger(RunService.class);

    private static final int HISTORY_LIMIT = 40;
    private static final String EVENT_OUTCOME = "run.outcome";

    private final AidaProperties props;
    private final AgentClient agentClient;
    private final RunChannelRegistry registry;
    private final RunRepository repository;
    private final RunEventBus bus;
    private final com.aida.run.service.RunEventWriter eventWriter;
    private final ConversationService conversations;
    private final AttachmentService attachments;
    private final ModelProviderService models;
    private final SessionLocks locks;
    private final LocalEndpoint localEndpoint;
    private final ExecutorService executor;
    private final TodoService todos;
    private final BgTaskService bgTasks;
    private final ToolCallService toolCalls;
    private final CancelSignal cancelSignal;
    private final ApplicationEventPublisher events;
    /** M5：外部工具与技能都随 run 下发（密钥只在这次请求的内存里）。 */
    private final McpServerService mcpServers;
    private final SkillService skills;
    /** M5-P3：压缩事件落库（记忆页的"压缩前/后"就靠它）。 */
    private final CompactionEventService compactions;

    public RunService(AidaProperties props, AgentClient agentClient, RunChannelRegistry registry,
                      RunRepository repository, RunEventBus bus, RunEventWriter eventWriter,
                      ConversationService conversations, AttachmentService attachments,
                      ModelProviderService models,
                      SessionLocks locks, LocalEndpoint localEndpoint,
                      TodoService todos, BgTaskService bgTasks, ToolCallService toolCalls,
                      CancelSignal cancelSignal, ApplicationEventPublisher events,
                      McpServerService mcpServers, SkillService skills,
                      CompactionEventService compactions,
                      @Qualifier("aidaRunExecutor") ExecutorService executor) {
        this.props = props;
        this.agentClient = agentClient;
        this.registry = registry;
        this.repository = repository;
        this.bus = bus;
        this.eventWriter = eventWriter;
        this.conversations = conversations;
        this.attachments = attachments;
        this.models = models;
        this.locks = locks;
        this.localEndpoint = localEndpoint;
        this.todos = todos;
        this.bgTasks = bgTasks;
        this.toolCalls = toolCalls;
        this.cancelSignal = cancelSignal;
        this.events = events;
        this.mcpServers = mcpServers;
        this.skills = skills;
        this.compactions = compactions;
        this.executor = executor;
    }

    // ------------------------------------------------------------------ 启动

    public record StartResult(String runId, String userMessageId, long userMessageSeq) {
    }

    /** 恢复审批时用：只带续跑必需的字段，不碰权限判定本身。 */
    public record ApprovalResume(String runId, String sessionId, String approvalId, String toolCallId,
                                 String decision, String inputDigest, String comment) {
    }

    public StartResult start(String sessionId, String text, List<AttachmentService.Input> attachmentInputs,
                             List<String> skillIds, String user, String traceId) {
        boolean hasText = text != null && !text.isBlank();
        List<AttachmentService.Input> inputs = attachmentInputs == null ? List.of() : attachmentInputs;
        if (!hasText && inputs.isEmpty()) {
            throw new BizException(ErrorCode.MESSAGE_EMPTY);
        }
        String prompt = hasText ? text : "";
        ChatSessionEntity session = conversations.requireSession(sessionId, user);
        if (!locks.tryAcquire(sessionId)) {
            throw new BizException(ErrorCode.RUN_BUSY);
        }
        boolean handedOff = false;
        try {
            ModelProviderService.RuntimeModel model = models.resolveForRun();
            // 历史必须在写入本轮用户消息之前快照，否则 agent 拿到的 history 会重复最后一句
            List<Map<String, Object>> history = historyOf(sessionId);
            ChatMessageEntity userMessage = conversations.appendMessage(
                    sessionId, null, "user", prompt, inputs.isEmpty() ? "text" : "text+attachment", 0, 0);
            // 附件必须挂在 messageId 上：它是"这条消息带了什么"的唯一凭据
            List<ChatAttachmentEntity> bound = attachments.bind(userMessage.getId(), user, inputs);
            conversations.touchSession(sessionId, hasText ? prompt : attachments.titleHint(bound));

            String runId = Ulid.next();
            repository.createRun(runId, sessionId, session.getEntry(), model.model(), traceId, user);
            RunChannel channel = registry.create(runId);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("runId", runId);
            body.put("sessionId", sessionId);
            body.put("threadId", sessionId);
            body.put("entry", session.getEntry());
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("type", "user_message");
            input.put("text", prompt);
            input.put("attachments", attachmentPayload(bound));
            body.put("input", input);
            body.put("history", history);
            body.put("model", modelPayload(model));
            body.put("policy", policySnapshot(session.getEntry(), session.getPermissionMode()));
            body.put("limits", limits());
            // 清单随 run 下发：服务重启后图 state 没了，但"做到哪一步"不该丢
            body.put("todos", todos.activeItems(sessionId));
            body.put("callbackBase", localEndpoint.baseUrl());
            // M3：检索与记忆都要 userId 做隔离；embedding 配置随请求下发，密钥不落 agent 盘
            String runUser = user == null ? "" : user;
            body.put("userId", runUser);
            body.put("embedding", embeddingPayload());
            body.put("knowledge", knowledgePayload());
            // M5：外部工具（含密钥，每次解密下发）与技能目录；activeSkills 是本轮预加载的全文
            body.put("mcpServers", mcpServers.payloadForRun(runUser));
            body.put("skills", skills.catalog(runUser));
            body.put("activeSkills", activeSkillPayload(runUser, skillIds));

            executor.submit(() -> relay(runId, sessionId, runUser, body, channel, traceId, false));
            handedOff = true;
            log.info("run 已启动：run={} session={} model={}", runId, sessionId, model.model());
            return new StartResult(runId, userMessage.getId(), userMessage.getSeq());
        } finally {
            // 只有成功交接给 relay 线程才由它释放；异常路径在这里放掉，避免会话被永久锁死
            if (!handedOff) {
                locks.release(sessionId);
            }
        }
    }

    // ------------------------------------------------------------------ 审批恢复

    public void resume(ApprovalResume resume, String traceId) {
        RunChannel channel = registry.find(resume.runId());
        if (channel == null || channel.isClosed()) {
            // 服务重启过：checkpoint 可能还在（Redis 7 天），但内存通道已没了。
            // 重新建一个通道，让前端仍能收后续 token。
            log.warn("resume 时通道不存在，重建：run={}", resume.runId());
            channel = registry.create(resume.runId());
        }
        // 审批挂起期间会话锁仍被这次 run 占着（防止并发起第二个 run 撞 checkpoint）。
        // 只有"服务重启后锁丢了"这种情况才需要重新占用。
        boolean acquiredHere = false;
        if (!locks.isHeld(resume.sessionId())) {
            if (!locks.tryAcquire(resume.sessionId())) {
                throw new BizException(ErrorCode.RUN_BUSY);
            }
            acquiredHere = true;
        }
        boolean handedOff = false;
        try {
            ModelProviderService.RuntimeModel model = models.resolveForRun();
            repository.updateStatus(resume.runId(), "RUNNING", null, null, null, null, null, false);
            bus.publish(resume.runId(), "run.status", Map.of("runId", resume.runId(), "status", "RUNNING"));

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("runId", resume.runId());
            body.put("sessionId", resume.sessionId());
            body.put("approvalId", resume.approvalId());
            body.put("toolCallId", resume.toolCallId());
            body.put("decision", resume.decision());
            body.put("inputDigest", resume.inputDigest());
            body.put("comment", resume.comment());
            body.put("model", modelPayload(model));
            body.put("limits", limits());
            body.put("callbackBase", localEndpoint.baseUrl());
            // 恢复后仍要能落记忆与引用：user / embedding 必须重发（密钥只在内存）。
            // userId 以会话归属为准，而不是"谁点的审批"——定时任务没有登录态。
            String runUser = conversations.requireSession(resume.sessionId(), null).getUserId();
            body.put("userId", runUser == null ? "" : runUser);
            body.put("embedding", embeddingPayload());
            body.put("knowledge", knowledgePayload());

            RunChannel target = channel;
            executor.submit(() -> relay(resume.runId(), resume.sessionId(), runUser, body, target, traceId, true));
            handedOff = true;
        } finally {
            if (!handedOff && acquiredHere) {
                locks.release(resume.sessionId());
            }
        }
    }

    // ------------------------------------------------------------------ 归属

    /**
     * run 归属校验（M5-P3）：跨用户看别人的 run / 轨迹 / 工具调用一律 403。
     *
     * <p>放在服务层而不是只放控制器：内部链路（IM、定时任务）走的是系统上下文
     * （userId 为空），它们不该被这里挡住；而控制器是唯一有登录态的地方，
     * 两者用同一段判定才不会有"某条入口漏了"。</p>
     */
    public void requireOwner(String runId, String userId) {
        OwnershipGuard.check(userId, repository.findUserId(runId), "运行记录");
    }

    // ------------------------------------------------------------------ 取消

    public boolean cancel(String runId) {
        RunChannel channel = registry.find(runId);
        if (channel == null) {
            throw new BizException(ErrorCode.RUN_NOT_FOUND);
        }
        // 两条路一起走：Redis 标记给"跑在别的进程/正在长任务里"的 agent；
        // 内部 HTTP 让当前进程里的 task 立刻停下（详见 CancelSignal 的注释）
        cancelSignal.mark(runId);
        agentClient.cancelRun(runId);
        String sessionId = repository.findSessionId(runId);
        if (sessionId != null) {
            locks.release(sessionId);
        }
        Map<String, Object> data = Map.of("runId", runId, "status", "CANCELLED");
        bus.publish(runId, "run.status", data);
        repository.updateStatus(runId, "CANCELLED", null, null, null, "RUN_CANCELLED",
                "用户取消", true);
        channel.close("CANCELLED");
        bus.flush(runId);
        events.publishEvent(new RunFinishedEvent(runId, sessionId, "CANCELLED"));
        return true;
    }

    /**
     * 重跑一次被中断的 run（M2 验收 5 的"可续跑"）。
     *
     * <p>口径必须说清楚：这是**重跑整轮**，不是恢复到中断前的那一步。
     * 从图中间态恢复需要 checkpoint + 同一份 state，而进程被 kill 时
     * checkpoint 可能停在一个"半写"的位置，硬恢复会出现"工具执行了但模型不知道"。
     * 重跑同一句输入是唯一不会骗人的做法：模型看到的是完整历史 + 同一句请求，
     * 它会自己判断哪些事已经做过（必要时用 todo_write 重新对齐）。</p>
     */
    public StartResult retry(String runId, String user, String traceId) {
        String sessionId = repository.findSessionId(runId);
        if (sessionId == null) {
            throw new BizException(ErrorCode.RUN_NOT_FOUND);
        }
        String prompt = conversations.lastUserMessage(sessionId);
        if (prompt == null || prompt.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "找不到可重跑的用户输入");
        }
        log.info("重跑 run：from={} session={}", runId, sessionId);
        // 附件不重放：它已经绑在原来那条消息上，历史里会以占位符出现
        // 重跑只重放文本：原先选中的技能不跟着重放（用户可能就是想换个方式再来一次）
        return start(sessionId, prompt, List.of(), List.of(), user, traceId);
    }

    /**
     * run 快照：状态 + 已产生的事件游标。
     *
     * <p>内存通道还在时用通道的 seq（最新），否则退回库里已落库的最大 seq。
     * 前端刷新页面靠它决定"从哪继续订阅"。</p>
     */
    public record RunSnapshot(String runId, String status, long lastSeq) {
    }

    public RunSnapshot snapshot(String runId) {
        RunChannel channel = registry.find(runId);
        if (channel != null) {
            return new RunSnapshot(runId, channel.status(), channel.lastSeq());
        }
        if (!repository.exists(runId)) {
            throw new BizException(ErrorCode.RUN_NOT_FOUND);
        }
        // 通道没了（进程重启/run 早已结束）：状态必须读库，不能一律当 COMPLETED。
        // 否则前端会把 INTERRUPTED 的 run 显示成"已完成"，用户以为事情做完了。
        String status = repository.findStatus(runId);
        return new RunSnapshot(runId, status == null ? "INTERRUPTED" : status, eventWriter.maxSeq(runId));
    }

    // ------------------------------------------------------------------ 订阅

    public SseEmitter subscribe(String runId, long lastEventId, String traceId) {
        RunChannel channel = registry.find(runId);
        List<RunEvent> replay = eventWriter.loadAfter(runId, lastEventId, 2000);
        if (replay.isEmpty() && channel == null && !repository.exists(runId)) {
            throw new BizException(ErrorCode.RUN_NOT_FOUND);
        }
        long timeoutMs = props.getEcho().getStreamTimeoutMs();
        SseEmitter emitter = new SseEmitter(timeoutMs);
        emitter.onTimeout(emitter::complete);
        executor.submit(() -> pump(channel, replay, emitter, lastEventId, traceId));
        return emitter;
    }

    // ------------------------------------------------------------------ relay

    /**
     * 后台线程：把 agent 的流搬进 RunChannel。
     *
     * @param resumed 区分首跑与审批恢复（日志与状态迁移不同）
     */
    private void relay(String runId, String sessionId, String userId, Map<String, Object> body, RunChannel channel,
                       String traceId, boolean resumed) {
        TraceIdHolder.bind(traceId);
        long startedAt = System.nanoTime();
        AssistantCollector collector = new AssistantCollector(sessionId, runId, conversations);
        Map<String, Object> outcome = null;
        try {
            if (!resumed) {
                bus.publish(runId, "run.started", Map.of(
                        "runId", runId,
                        "model", String.valueOf(((Map<?, ?>) body.get("model")).get("model")),
                        "traceId", traceId == null ? "" : traceId));
            }
            agentClient.startOrResume(resumed, runId, body, traceId, event -> {
                try {
                    handleAgentEvent(runId, sessionId, userId, event, collector);
                } catch (RuntimeException ex) {
                    log.warn("转发事件失败：run={} type={} err={}", runId, event.type(), ex.toString());
                }
            });
        } catch (BizException ex) {
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("status", "FAILED");
            failure.put("code", String.valueOf(ex.getErrorCode().code()));
            failure.put("message", ex.getMessage());
            outcome = failure;
        } catch (Exception ex) {
            log.error("run 中继异常：run={}", runId, ex);
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("status", "FAILED");
            failure.put("code", "AGENT_STREAM_ERROR");
            failure.put("message", ex.getMessage() == null ? ex.toString() : ex.getMessage());
            outcome = failure;
        } finally {
            collector.finish();
            if (outcome == null) {
                outcome = collector.outcome;
            }
            if (outcome == null) {
                outcome = Map.of("status", "FAILED", "code", "AGENT_STREAM_ERROR",
                        "message", "agent 未上报结局（连接意外结束）");
            }
            finish(runId, sessionId, channel, outcome, (System.nanoTime() - startedAt) / 1_000_000);
            bus.flush(runId);
            // 审批挂起不是终态：锁要留给"恢复"这一步，否则用户审批期间可以再起一个 run
            if (!"WAITING_APPROVAL".equals(String.valueOf(outcome.get("status")))) {
                locks.release(sessionId);
            }
            TraceIdHolder.clear();
        }
    }

    @SuppressWarnings("unchecked")
    private void handleAgentEvent(String runId, String sessionId, String userId, AgentEvent event,
                                  AssistantCollector collector) {
        String type = event.type();
        Map<String, Object> data = event.data();

        if (EVENT_OUTCOME.equals(type)) {
            // 内部事件：不上前端，只用来决定 run 终态
            collector.outcome = data;
            return;
        }
        if ("message.delta".equals(type)) {
            collector.onDelta(data);
        } else if ("message.end".equals(type)) {
            collector.onUsage(data);
            collector.onEnd(data);
        } else if ("message.start".equals(type)) {
            collector.onStart(data);
        } else if ("kb.citations".equals(type)) {
            // 引用落库走事件，run 不直接依赖 knowledge 的内部实现（ADR-0001 §4）
            if (data.get("items") instanceof List<?> list) {
                events.publishEvent(new com.aida.common.event.CitationsEvent(
                        runId, sessionId, userId, (List<Map<String, Object>>) list));
            }
        } else if ("todo.updated".equals(type)) {
            // 清单落库：刷新页面、重开浏览器都能看到同一份进度
            Object items = data.get("items");
            if (items instanceof List<?> list) {
                todos.sync(sessionId, runId, (List<Map<String, Object>>) list);
            }
        } else if ("compact".equals(type)) {
            // 压缩证据：层数、丢了几条、压缩前后 token。前端实时看 run_event，
            // 事后回看走 compaction_event（run_event 有 30 天保留期）
            compactions.record(runId, sessionId, userId, data);
            log.info("上下文已压缩：run={} layer={} {} -> {} 条，token {} -> {}",
                    runId, data.get("layer"), data.get("beforeMessages"), data.get("afterMessages"),
                    data.get("tokensBefore"), data.get("tokensAfter"));
        } else if ("task.card".equals(type)) {
            // 任务卡：压缩时要原样保留的约束，存在会话上供界面展示
            conversations.updateTaskCard(sessionId, data.get("taskCard"));
        } else if ("bg.start".equals(type)) {
            bgTasks.onStart(runId, sessionId, null, data);
        } else if ("tool.output".equals(type)) {
            // 工具真实返回值：排查"界面没反应"时，第一个要看的就是这一行
            toolCalls.recordOutput(text(data.get("toolCallId")), text(data.get("preview")));
            log.info("工具结果：run={} tool={} ok={} code={} preview={}",
                    runId, data.get("toolCallId"), data.get("ok"), data.get("errorCode"),
                    shortText(data.get("preview"), 160));
        } else if ("tool.end".equals(type)) {
            // 落库终态：tool_call 的 status/duration/error 以前永远是 PENDING/0/空
            toolCalls.finish(text(data.get("toolCallId")), text(data.get("status")),
                    longValue(data.get("durationMs")), text(data.get("reason")));
            log.info("工具结束：run={} tool={} status={} cost={}ms",
                    runId, data.get("toolCallId"), data.get("status"), data.get("durationMs"));
        }
        bus.publish(runId, type, data);
    }

    private void finish(String runId, String sessionId, RunChannel channel,
                        Map<String, Object> outcome, long durationMs) {
        String status = String.valueOf(outcome.getOrDefault("status", "FAILED"));
        int steps = intOf(outcome.get("steps"));
        Map<?, ?> usage = outcome.get("usage") instanceof Map<?, ?> map ? map : Map.of();
        int promptTokens = intOf(usage.get("input_tokens"));
        int completionTokens = intOf(usage.get("output_tokens"));

        switch (status) {
            case "COMPLETED" -> {
                bus.publish(runId, "run.completed", Map.of(
                        "runId", runId, "durationMs", durationMs,
                        "usage", Map.of("promptTokens", promptTokens, "completionTokens", completionTokens)));
                repository.updateStatus(runId, "COMPLETED", steps, promptTokens, completionTokens,
                        null, null, true);
                channel.close("COMPLETED");
            }
            case "WAITING_APPROVAL" -> {
                // 图已挂起：通道保持打开，SSE 订阅者继续等审批恢复后的 token
                bus.publish(runId, "run.status", Map.of("runId", runId, "status", "WAITING_APPROVAL"));
                repository.updateStatus(runId, "WAITING_APPROVAL", steps, promptTokens, completionTokens,
                        null, null, false);
                channel.setStatus("WAITING_APPROVAL");
            }
            case "CANCELLED" -> {
                bus.publish(runId, "run.status", Map.of("runId", runId, "status", "CANCELLED"));
                repository.updateStatus(runId, "CANCELLED", steps, promptTokens, completionTokens,
                        "RUN_CANCELLED", "run 已取消", true);
                channel.close("CANCELLED");
            }
            default -> {
                String code = String.valueOf(outcome.getOrDefault("code", "AGENT_RUN_ERROR"));
                String message = String.valueOf(outcome.getOrDefault("message", "run 失败"));
                bus.publish(runId, "run.failed", Map.of("runId", runId, "code", code, "message", message));
                repository.updateStatus(runId, "FAILED", steps, promptTokens, completionTokens,
                        code.length() > 16 ? code.substring(0, 16) : code, message, true);
                channel.close("FAILED");
            }
        }
        log.info("run 收尾：run={} status={} steps={} durationMs={}", runId, status, steps, durationMs);
        // 终态事件（定时任务回写 last_status、M4 微信回推都靠它；挂起不算终态）
        if (!"WAITING_APPROVAL".equals(status)) {
            events.publishEvent(new RunFinishedEvent(runId, sessionId, status));
        }
    }

    // ------------------------------------------------------------------ pump

    private void pump(RunChannel channel, List<RunEvent> replay, SseEmitter emitter,
                      long lastEventId, String traceId) {
        TraceIdHolder.bind(traceId == null || traceId.isBlank() ? TraceIdHolder.newTraceId() : traceId);
        long heartbeatMs = Math.max(1_000L, props.getEcho().getHeartbeatSec() * 1000L);
        long cursor = lastEventId;
        try {
            // 1) 先补历史（跨重启唯一来源），顺便把游标推到最新
            for (RunEvent event : replay) {
                send(emitter, event);
                cursor = Math.max(cursor, event.seq());
            }
            // 2) 再挂实时流；run 已结束且没有新事件时直接收尾
            if (channel == null) {
                emitter.complete();
                return;
            }
            while (true) {
                RunEvent event = channel.awaitNext(cursor, heartbeatMs);
                if (event != null) {
                    send(emitter, event);
                    cursor = event.seq();
                    continue;
                }
                if (channel.isClosed() && channel.lastSeq() <= cursor) {
                    break;
                }
                emitter.send(SseEmitter.event()
                        .name("heartbeat")
                        .data(Map.of("ts", System.currentTimeMillis()), MediaType.APPLICATION_JSON));
            }
            emitter.complete();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (Exception ex) {
            // 客户端断开（刷新页面、关标签、切网）是常态，不是错误：
            // completeWithError 会把它再抛回容器 → 全局异常处理器 → 试图往
            // text/event-stream 响应体里写 JSON，最终只留下两条噪音日志。
            if (ClientAbort.isClientAbort(ex)) {
                log.debug("SSE 订阅者已断开：runId={}", channel == null ? "-" : channel.runId());
            } else {
                log.warn("SSE 推送失败，已结束本次订阅：runId={} err={}",
                        channel == null ? "-" : channel.runId(), ex.toString());
            }
            emitter.complete();
        } finally {
            TraceIdHolder.clear();
        }
    }


    private void send(SseEmitter emitter, RunEvent event) throws IOException {
        emitter.send(SseEmitter.event()
                .id(Long.toString(event.seq()))
                .name(event.type())
                .data(event.data(), MediaType.APPLICATION_JSON));
    }

    // ------------------------------------------------------------------ 辅助

    private List<Map<String, Object>> historyOf(String sessionId) {
        List<ChatMessageEntity> rows = conversations.recentHistory(sessionId, HISTORY_LIMIT);
        // 历史里的附件降级成占位符（P1）：重发图片 base64 等于每轮烧穿上下文
        Map<String, List<ChatAttachmentEntity>> grouped = attachments.byMessageIds(
                rows.stream().map(ChatMessageEntity::getId).toList());
        List<Map<String, Object>> history = new ArrayList<>();
        for (ChatMessageEntity message : rows) {
            String content = message.getContent() == null ? "" : message.getContent();
            String placeholders = attachments.placeholderText(
                    grouped.getOrDefault(message.getId(), List.of()));
            if (!placeholders.isEmpty()) {
                content = content.isBlank() ? placeholders : content + "\n" + placeholders;
            }
            history.add(Map.of("role", message.getRole(), "content", content));
        }
        return history;
    }

    /**
     * 附件元数据（不叫"内容"）：字节由 agent 通过 {@code /internal/v1/files/{id}/content} 现取。
     *
     * <p>为什么不在这一步 base64：一条消息最多 4 个附件、单个 20MB，
     * 塞进 run 请求就是把 Java 堆和 agent 内存一起押上。</p>
     */
    private List<Map<String, Object>> attachmentPayload(List<ChatAttachmentEntity> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> payload = new ArrayList<>(rows.size());
        for (ChatAttachmentEntity row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("fileId", row.getFileId());
            item.put("kind", row.getKind());
            item.put("name", row.getName());
            item.put("mime", row.getMime() == null ? "" : row.getMime());
            item.put("sizeBytes", row.getSizeBytes() == null ? 0 : row.getSizeBytes());
            item.put("caption", row.getCaption() == null ? "" : row.getCaption());
            payload.add(item);
        }
        return payload;
    }

    private Map<String, Object> modelPayload(ModelProviderService.RuntimeModel model) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("baseUrl", model.baseUrl());
        payload.put("apiKey", model.apiKey());
        payload.put("model", model.model());
        payload.put("temperature", model.temperature());
        payload.put("maxTokens", model.maxTokens());
        // P3：能力随模型下发。
        // visionUnconfirmed 单独给一个标志：**没探测过 ≠ 不支持**，
        // 后者会让"刚换成多模态模型"的用户发不出图（最容易被误解成功能坏了）。
        // 所以只在明确 UNSUPPORTED 时才让 agent 降级，未确认时照常发图。
        payload.put("vision", model.supportsVision());
        payload.put("visionState", model.visionState() == null ? "" : model.visionState());
        payload.put("visionUnconfirmed", model.visionState() == null);
        return payload;
    }

    /**
     * 本轮预加载的技能（聊天栏里选中的那几个）。
     *
     * <p>为什么预加载全文而不是只给名字：选了技能就是"这一轮按它做"，
     * 再让模型多走一次 load_skill 往返既慢又可能被它忽略。没选中的技能仍然只进目录。</p>
     */
    private List<Map<String, Object>> activeSkillPayload(String userId, List<String> skillIds) {
        if (skillIds == null || skillIds.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> payload = new ArrayList<>();
        for (String id : skillIds) {
            if (id == null || id.isBlank() || payload.size() >= 10) {
                continue;
            }
            try {
                payload.add(skills.full(userId, id));
            } catch (RuntimeException ex) {
                log.warn("技能预加载失败，已跳过：id={} err={}", id, ex.toString());
            }
        }
        return payload;
    }

    private Map<String, Object> policySnapshot(String entry, String permissionMode) {
        // 规则实体由 agent 在需要时向后端要判定结果，这里只下发"入口 + 档位"
        // 档位仅用于 agent 侧拼提示词与排障；真正判定仍只认 Java（SPEC §8.4）
        return Map.of(
                "entry", entry == null ? "WEB" : entry,
                "permissionMode", permissionMode == null ? "STRICT" : permissionMode,
                "autoApproveAllowed", true);
    }

    private Map<String, Object> limits() {
        return Map.of(
                "maxSteps", props.getRun().getMaxSteps(),
                "timeoutSec", props.getRun().getTimeoutSec(),
                "maxTokens", props.getRun().getMaxTokens());
    }

    /** embedding 配置（M3）：没有配置时下发 null，agent 会跳过检索与记忆。 */
    private Map<String, Object> embeddingPayload() {
        if (!props.getKnowledge().isEnabled()) {
            return null;
        }
        ModelProviderService.RuntimeModel embedding = models.resolveForEmbedding();
        if (embedding == null) {
            return null;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("baseUrl", embedding.baseUrl());
        payload.put("apiKey", embedding.apiKey() == null ? "" : embedding.apiKey());
        payload.put("model", embedding.model());
        payload.put("dim", props.getKnowledge().getDim());
        return payload;
    }

    /** 检索/记忆参数：条数与阈值都属于"提示词策略"，由后端统一下发。 */
    private Map<String, Object> knowledgePayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("enabled", props.getKnowledge().isEnabled());
        payload.put("collectionPrefix", props.getKnowledge().getCollectionPrefix());
        payload.put("memoryCollection", props.getKnowledge().getMemoryCollection());
        payload.put("topK", props.getKnowledge().getSearchTopK());
        payload.put("topN", props.getKnowledge().getSearchTopN());
        payload.put("minScore", props.getKnowledge().getMinScore());
        payload.put("memoryTopN", props.getKnowledge().getMemoryTopN());
        payload.put("memoryMinScore", props.getKnowledge().getMemoryMinScore());
        payload.put("memoryDupThreshold", props.getKnowledge().getMemoryDupThreshold());
        payload.put("memoryMaxCandidates", props.getKnowledge().getMemoryMaxCandidates());
        payload.put("maxMemoryPerUser", props.getKnowledge().getMaxMemoryPerUser());
        return payload;
    }

    private static String shortText(Object value, int max) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value).replace('\n', ' ');
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static Long longValue(Object value) {
        return value instanceof Number number ? number.longValue() : null;
    }

    private static int intOf(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return value == null ? 0 : Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /** 按 messageId 收集 assistant 文本，message.end 时落库（挂起前也能看到半截回答）。 */
    private static final class AssistantCollector {

        private final String sessionId;
        private final String runId;
        private final ConversationService conversations;
        private final Map<String, String> texts = new LinkedHashMap<>();
        private final Map<String, int[]> tokens = new LinkedHashMap<>();
        private String currentId;
        private volatile Map<String, Object> outcome;

        AssistantCollector(String sessionId, String runId, ConversationService conversations) {
            this.sessionId = sessionId;
            this.runId = runId;
            this.conversations = conversations;
        }

        void onStart(Map<String, Object> data) {
            Object id = data.get("messageId");
            if (id != null) {
                currentId = String.valueOf(id);
                texts.putIfAbsent(currentId, "");
            }
        }

        void onDelta(Map<String, Object> data) {
            String id = data.get("messageId") == null ? currentId : String.valueOf(data.get("messageId"));
            if (id == null) {
                return;
            }
            Object delta = data.get("delta");
            texts.merge(id, delta == null ? "" : String.valueOf(delta), String::concat);
        }

        void onEnd(Map<String, Object> data) {
            String id = data.get("messageId") == null ? currentId : String.valueOf(data.get("messageId"));
            if (id == null) {
                return;
            }
            String text = texts.getOrDefault(id, "");
            if (text.isBlank()) {
                return;
            }
            int[] usage = tokens.getOrDefault(id, new int[]{0, 0});
            conversations.appendMessage(sessionId, runId, "assistant", text, "text", usage[0], usage[1]);
            texts.put(id, "");
        }

        /** message.end 里带 usage，按 messageId 记下来落到 chat_message.token_in/out。 */
        void onUsage(Map<String, Object> data) {
            String id = data.get("messageId") == null ? currentId : String.valueOf(data.get("messageId"));
            if (id == null) {
                return;
            }
            if (data.get("usage") instanceof Map<?, ?> usage) {
                tokens.put(id, new int[]{intOf(usage.get("input_tokens")), intOf(usage.get("output_tokens"))});
            }
        }

        /** 兜底：流结束时还有没收到 message.end 的残片（例如 agent 崩溃）。 */
        void finish() {
            for (Map.Entry<String, String> entry : texts.entrySet()) {
                if (!entry.getValue().isBlank()) {
                    conversations.appendMessage(sessionId, runId, "assistant", entry.getValue(), "text", 0, 0);
                    texts.put(entry.getKey(), "");
                }
            }
        }
    }
}
