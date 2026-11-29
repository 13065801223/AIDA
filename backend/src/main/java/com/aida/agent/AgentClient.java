package com.aida.agent;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.TraceIdHolder;
import com.aida.config.AidaProperties;
import com.aida.internal.LocalEndpoint;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * backend → agent 的内部客户端：只走 REST + SSE，凭证用 X-Internal-Token（SPEC §5.3）。
 *
 * <p>每次请求都带两个内部头：</p>
 * <ul>
 *   <li>{@code X-Internal-Token}：唯一信任来源；</li>
 *   <li>{@code X-AIDA-Callback-Base}：告诉 agent「回来找我判定权限」的地址，
 *       agent 只接受回环地址（防 SSRF）。</li>
 * </ul>
 */
@Component
public class AgentClient {

    private static final Logger log = LoggerFactory.getLogger(AgentClient.class);

    private static final String HEADER_INTERNAL_TOKEN = "X-Internal-Token";
    private static final String HEADER_CALLBACK_BASE = "X-AIDA-Callback-Base";

    /** agent 的 MCP 内部路径（status / probe / reload 都在这个前缀下）。 */
    private static final String MCP_PATH = "/internal/v1/mcp";

    private final AidaProperties props;
    private final ObjectMapper objectMapper;
    private final LocalEndpoint localEndpoint;
    private final HttpClient httpClient;

    public AgentClient(AidaProperties props, ObjectMapper objectMapper, LocalEndpoint localEndpoint) {
        this.props = props;
        this.objectMapper = objectMapper;
        this.localEndpoint = localEndpoint;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    // ------------------------------------------------------------------ 对外

    /** M0 回显流（保留，作为链路自检手段）。 */
    public void streamEcho(String runId, String text, String traceId, Consumer<AgentEvent> consumer) {
        stream(trimTrailingSlash(baseUrl()) + props.getAgent().getEchoPath(),
                encode(Map.of("runId", runId, "text", text)), traceId, consumer);
    }

    public void startRun(Map<String, Object> body, String traceId, Consumer<AgentEvent> consumer) {
        stream(trimTrailingSlash(baseUrl()) + props.getAgent().getRunPath(), encode(body), traceId, consumer);
    }

    /** 首跑与审批恢复走的是同一个流式解析，只是路径不同。 */
    public void startOrResume(boolean resumed, String runId, Map<String, Object> body,
                              String traceId, Consumer<AgentEvent> consumer) {
        if (resumed) {
            resumeRun(runId, body, traceId, consumer);
        } else {
            startRun(body, traceId, consumer);
        }
    }

    public void resumeRun(String runId, Map<String, Object> body, String traceId, Consumer<AgentEvent> consumer) {
        String path = trimTrailingSlash(baseUrl()) + props.getAgent().getRunPath()
                + "/" + runId + "/resume";
        stream(path, encode(body), traceId, consumer);
    }

    /** 取消是尽力而为：agent 不在线时忽略。 */
    public void cancelRun(String runId) {
        String path = trimTrailingSlash(baseUrl()) + props.getAgent().getRunPath() + "/" + runId + "/cancel";
        HttpRequest request = HttpRequest.newBuilder(URI.create(path))
                .timeout(Duration.ofSeconds(5))
                .header(HEADER_INTERNAL_TOKEN, props.getAgent().getInternalToken())
                .header(HEADER_CALLBACK_BASE, localEndpoint.baseUrl())
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        try {
            httpClient.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (IOException ex) {
            log.warn("取消 run 失败（agent 不可达）：runId={} err={}", runId, ex.toString());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 后台任务列表（M2）。agent 不可达时返回空 Map——调用方据此退化为"只用库里的状态"。
     */
    public Map<String, Object> getBgTasks(String runId) {
        String path = trimTrailingSlash(baseUrl()) + props.getAgent().getBgTasksPath()
                + (runId == null || runId.isBlank() ? "" : "?runId=" + runId);
        return getJson(path, "查询后台任务");
    }

    /** 后台任务输出（透传 agent 的日志窗口）。 */
    public Map<String, Object> getBgOutput(String taskId, int maxChars, int offset) {
        String path = trimTrailingSlash(baseUrl()) + props.getAgent().getBgTasksPath() + "/"
                + taskId + "/output?max_chars=" + Math.max(0, maxChars) + "&offset=" + Math.max(0, offset);
        return getJson(path, "读取后台任务输出");
    }

    // ------------------------------------------------------------------ MCP（M5）

    /** MCP 运行状态（进程是否在跑、工具数、重启次数）。agent 不可达时返回空 Map。 */
    public Map<String, Object> mcpStatus() {
        return getJson(trimTrailingSlash(baseUrl()) + MCP_PATH + "/status", "查询 MCP 状态");
    }

    /**
     * 测试连接：让 agent 用给定配置起一次临时客户端并拉 tools/list。
     *
     * <p>超时给到 240s：stdio 服务首次 {@code npx} / {@code uvx} 要下载包，30s 根本不够；
     * 这里宁可让用户多等，也不要让他看到"配置没问题但一直超时"。</p>
     */
    public Map<String, Object> mcpProbe(Map<String, Object> spec) {
        return postJson(trimTrailingSlash(baseUrl()) + MCP_PATH + "/probe", spec, 240, "MCP 连接测试");
    }

    // ------------------------------------------------------------------ 知识库（M3）

    /**
     * 解析 + 切片 + 向量化。**同步等待**：调用方是 TaskBus worker，
     * 它需要"成功/失败"来决定 ack 还是重试；长任务靠心跳续租约，不靠缩短超时。
     */
    public Map<String, Object> ingestDocument(Map<String, Object> body) {
        return postJson(trimTrailingSlash(baseUrl()) + props.getAgent().getKbPath() + "/ingest",
                body, props.getKnowledge().getIngestTimeoutSec(), "知识库解析");
    }

    /** 检索（带 userId 过滤）。 */
    public Map<String, Object> searchKnowledge(Map<String, Object> body) {
        return postJson(trimTrailingSlash(baseUrl()) + props.getAgent().getKbPath() + "/search",
                body, 30, "知识库检索");
    }

    /** 文档软删后清向量：失败只告警，检索侧还有 active 过滤兜底。 */
    public void forgetDocument(String docId, String userId) {
        try {
            postJson(trimTrailingSlash(baseUrl()) + props.getAgent().getKbPath() + "/forget",
                    Map.of("docId", docId, "userId", userId == null ? "" : userId), 15, "清理文档向量");
        } catch (RuntimeException ex) {
            log.warn("清理文档向量失败（检索侧有 active 过滤兜底）：doc={} err={}", docId, ex.toString());
        }
    }

    /**
     * 删除长期记忆的向量点（M5-P3 记忆管理界面）。
     *
     * <p>数据库行是软删，但向量库没有"软删"概念——不删的话，下一次召回仍会把
     * 用户刚删掉的记忆取回来。所以删除是两步：Java 标记 + agent 清向量。
     * 清理失败只告警：检索侧会按在库记录过滤掉已删条目（见 kb/memory.py）。</p>
     */
    public void forgetMemories(java.util.List<String> memoryIds, String userId) {
        if (memoryIds == null || memoryIds.isEmpty()) {
            return;
        }
        try {
            com.aida.config.AidaProperties.Knowledge knowledge = props.getKnowledge();
            String collection = knowledge.getMemoryCollection() + "_" + knowledge.getDim();
            postJson(trimTrailingSlash(baseUrl()) + props.getAgent().getKbPath() + "/memory/forget",
                    Map.of("memoryIds", memoryIds, "userId", userId == null ? "" : userId,
                            "collection", collection, "dim", knowledge.getDim()),
                    15, "清理记忆向量");
        } catch (RuntimeException ex) {
            log.warn("清理记忆向量失败：count={} err={}", memoryIds.size(), ex.toString());
        }
    }

    /** 内部 JSON POST：非 200 视为失败并抛 BizException（与 getJson 的"静默降级"不同）。 */
    public Map<String, Object> postJson(String url, Map<String, Object> body, int timeoutSec, String what) {
        String json = encode(body);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(5, timeoutSec)))
                .header("Content-Type", "application/json")
                .header(HEADER_INTERNAL_TOKEN, props.getAgent().getInternalToken())
                .header(HEADER_CALLBACK_BASE, localEndpoint.baseUrl())
                .header(TraceIdHolder.HEADER, String.valueOf(TraceIdHolder.current()))
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new BizException(ErrorCode.AGENT_UNAVAILABLE,
                        what + "失败：HTTP " + response.statusCode() + " " + shortBody(response.body()));
            }
            return objectMapper.readValue(response.body(),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                    });
        } catch (BizException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new BizException(ErrorCode.AGENT_UNAVAILABLE, what + "失败：" + ex.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BizException(ErrorCode.AGENT_STREAM_ERROR, what + "被中断");
        }
    }

    private static String shortBody(String body) {
        if (body == null) {
            return "";
        }
        String text = body.replace('\n', ' ');
        return text.length() <= 300 ? text : text.substring(0, 300) + "…";
    }

    // ------------------------------------------------------------------ 内部

    /** 内部 JSON GET：失败一律返回空 Map，让调用方决定怎么降级。 */
    private Map<String, Object> getJson(String url, String what) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .header(HEADER_INTERNAL_TOKEN, props.getAgent().getInternalToken())
                .header(HEADER_CALLBACK_BASE, localEndpoint.baseUrl())
                .GET()
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.debug("{} 失败：HTTP {} url={}", what, response.statusCode(), url);
                return Map.of();
            }
            return objectMapper.readValue(response.body(),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                    });
        } catch (IOException ex) {
            log.debug("{} 失败（agent 不可达）：{}", what, ex.toString());
            return Map.of();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Map.of();
        }
    }

    private String baseUrl() {
        return props.getAgent().getBaseUrl();
    }

    private String encode(Map<String, Object> body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (Exception ex) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "请求体序列化失败");
        }
    }

    private void stream(String url, String json, String traceId, Consumer<AgentEvent> consumer) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(props.getAgent().getTimeoutSec()))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .header(HEADER_INTERNAL_TOKEN, props.getAgent().getInternalToken())
                .header(HEADER_CALLBACK_BASE, localEndpoint.baseUrl())
                .header(TraceIdHolder.HEADER, traceId == null ? "" : traceId)
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();

        HttpResponse<Stream<String>> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofLines());
        } catch (IOException ex) {
            throw new BizException(ErrorCode.AGENT_UNAVAILABLE, "无法连接 Agent：" + ex.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BizException(ErrorCode.AGENT_STREAM_ERROR, "调用 Agent 被中断");
        }

        if (response.statusCode() != 200) {
            String hint = response.statusCode() == 401
                    ? "内部凭证校验失败（检查 AIDA_INTERNAL_TOKEN 是否两端一致）"
                    : "HTTP " + response.statusCode();
            throw new BizException(ErrorCode.AGENT_UNAVAILABLE, "Agent 拒绝请求：" + hint);
        }

        try (Stream<String> lines = response.body()) {
            parseSse(lines, consumer);
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BizException(ErrorCode.AGENT_STREAM_ERROR, "读取 Agent 流失败：" + ex.getMessage());
        }
    }

    /**
     * 最小 SSE 解析器：id / event / data 三字段，空行分帧，冒号开头是注释（心跳）。
     */
    private void parseSse(Stream<String> lines, Consumer<AgentEvent> consumer) {
        Iterator<String> iterator = lines.iterator();
        String id = null;
        String type = null;
        StringBuilder data = new StringBuilder();

        while (iterator.hasNext()) {
            String line = iterator.next();
            if (line.isEmpty()) {
                dispatch(id, type, data, consumer);
                id = null;
                type = null;
                data.setLength(0);
                continue;
            }
            if (line.charAt(0) == ':') {
                continue;
            }
            int colon = line.indexOf(':');
            String field = colon < 0 ? line : line.substring(0, colon);
            String value = colon < 0 ? "" : line.substring(colon + 1);
            if (!value.isEmpty() && value.charAt(0) == ' ') {
                value = value.substring(1);
            }
            switch (field) {
                case "id" -> id = value;
                case "event" -> type = value;
                case "data" -> {
                    if (!data.isEmpty()) {
                        data.append('\n');
                    }
                    data.append(value);
                }
                default -> {
                    // retry 等字段 M1 不需要
                }
            }
        }
        dispatch(id, type, data, consumer);
    }

    private void dispatch(String id, String type, StringBuilder data, Consumer<AgentEvent> consumer) {
        if (type == null || data.isEmpty()) {
            return;
        }
        Map<String, Object> payload;
        try {
            payload = objectMapper.readValue(data.toString(), new com.fasterxml.jackson.core.type.TypeReference<>() {
            });
        } catch (Exception ex) {
            log.warn("agent 事件 data 不是合法 JSON，按原文透传：type={}", type);
            payload = Map.of("raw", data.toString());
        }
        consumer.accept(new AgentEvent(id, type, payload));
    }

    private String trimTrailingSlash(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
