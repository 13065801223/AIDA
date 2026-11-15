package com.aida.run;

import com.aida.agent.AgentClient;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.TraceIdHolder;
import com.aida.common.Ulid;
import com.aida.config.AidaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

/**
 * SSE 回显链路的核心：
 *
 * <pre>
 * POST /echo         -> 建 run、立刻返回 runId，异步向 agent 拉流
 * GET  /echo/{id}/stream -> 按 seq 补发 + 实时转发，格式见 SPEC §5.2
 * </pre>
 */
@Service
public class EchoService {

    private static final Logger log = LoggerFactory.getLogger(EchoService.class);

    /** M0 的 echo run 只用这一个"模型"标识，避免前端误以为接了真实 LLM。 */
    private static final String ECHO_MODEL = "echo";

    private final AidaProperties props;
    private final AgentClient agentClient;
    private final RunChannelRegistry registry;
    private final RunRepository repository;
    private final ExecutorService executor;

    public EchoService(AidaProperties props, AgentClient agentClient, RunChannelRegistry registry,
                       RunRepository repository, @Qualifier("aidaRunExecutor") ExecutorService executor) {
        this.props = props;
        this.agentClient = agentClient;
        this.registry = registry;
        this.repository = repository;
        this.executor = executor;
    }

    public String start(String text, String traceId) {
        // 纯 ULID（26 字符），与 §6.1 的主键长度约束严格对齐；不加业务前缀
        String runId = Ulid.next();
        RunChannel channel = registry.create(runId);
        repository.createRun(runId, "WEB", ECHO_MODEL, traceId, currentUsername());
        executor.submit(() -> execute(runId, text, traceId, channel));
        log.info("echo run 已创建：runId={}, chars={}, traceId={}", runId, text.length(), traceId);
        return runId;
    }

    public SseEmitter stream(String runId, long lastEventId, String traceId) {
        long timeoutMs = props.getEcho().getStreamTimeoutMs();
        RunChannel channel = registry.find(runId);

        if (channel == null) {
            // 内存里没有：进程重启过，或 run 太老 —— 只能从 run_event 表补发
            List<RunEvent> history = repository.loadEvents(runId, lastEventId);
            if (history.isEmpty() && !repository.exists(runId)) {
                throw new BizException(ErrorCode.RUN_NOT_FOUND);
            }
            SseEmitter replay = new SseEmitter(timeoutMs);
            executor.submit(() -> replayOnly(replay, history, traceId));
            return replay;
        }

        SseEmitter emitter = new SseEmitter(timeoutMs);
        emitter.onTimeout(emitter::complete);
        executor.submit(() -> pump(channel, emitter, lastEventId, traceId));
        return emitter;
    }

    // ------------------------------------------------------------------ 生产端

    private void execute(String runId, String text, String traceId, RunChannel channel) {
        TraceIdHolder.bind(traceId);
        long startedAt = System.nanoTime();
        int steps = 0;
        try {
            publish(channel, "run.started", Map.of("runId", runId, "model", ECHO_MODEL, "traceId", traceId));
            steps++;

            agentClient.streamEcho(runId, text, traceId, event -> {
                if (relayable(event.type())) {
                    publish(channel, event.type(), event.data());
                }
            });

            long durationMs = (System.nanoTime() - startedAt) / 1_000_000;
            publish(channel, "run.completed", Map.of("runId", runId, "durationMs", durationMs));
            channel.close("COMPLETED");
            repository.finishRun(runId, "COMPLETED", steps, null, null);
            log.info("echo run 完成：runId={}, durationMs={}", runId, durationMs);
        } catch (Exception ex) {
            int code = ex instanceof BizException biz ? biz.getErrorCode().code() : ErrorCode.AGENT_STREAM_ERROR.code();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("runId", runId);
            data.put("code", code);
            data.put("message", ex.getMessage() == null ? "未知错误" : ex.getMessage());
            publish(channel, "run.failed", data);
            channel.close("FAILED");
            repository.finishRun(runId, "FAILED", steps, String.valueOf(code), ex.getMessage());
            log.error("echo run 失败：runId={}, err={}", runId, ex.getMessage(), ex);
        } finally {
            TraceIdHolder.clear();
        }
    }

    /** Java 侧只转发消息/工具类事件，run 生命周期由后端自己发，避免 seq 语义分叉。 */
    private boolean relayable(String type) {
        return type != null && (type.startsWith("message.") || type.startsWith("tool.") || "run.failed".equals(type));
    }

    private void publish(RunChannel channel, String type, Map<String, Object> data) {
        RunEvent event = channel.publish(type, data);
        repository.appendEvent(channel.runId(), event);
    }

    // ------------------------------------------------------------------ 消费端

    private void pump(RunChannel channel, SseEmitter emitter, long lastEventId, String traceId) {
        TraceIdHolder.bind(traceId == null || traceId.isBlank() ? TraceIdHolder.newTraceId() : traceId);
        long heartbeatMs = Math.max(1_000L, props.getEcho().getHeartbeatSec() * 1000L);
        long seq = Math.max(0L, lastEventId);
        try {
            while (true) {
                RunEvent event = channel.awaitNext(seq, heartbeatMs);
                if (event != null) {
                    send(emitter, event);
                    seq = event.seq();
                    continue;
                }
                if (channel.isClosed() && channel.lastSeq() <= seq) {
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
            // 绝大多数是客户端主动断开：只记 debug，不要 completeWithError（会再抛回容器）
            log.debug("SSE 连接结束：runId={}, reason={}", channel.runId(), ex.toString());
            emitter.complete();
        } finally {
            TraceIdHolder.clear();
        }
    }

    private void replayOnly(SseEmitter emitter, List<RunEvent> history, String traceId) {
        TraceIdHolder.bind(traceId == null || traceId.isBlank() ? TraceIdHolder.newTraceId() : traceId);
        try {
            for (RunEvent event : history) {
                send(emitter, event);
            }
            emitter.complete();
        } catch (Exception ex) {
            // 补发时断开：同上，安静收尾
            log.debug("补发连接已断开：reason={}", ex.toString());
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

    private String currentUsername() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return null;
        }
        return String.valueOf(authentication.getPrincipal());
    }
}
