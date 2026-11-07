package com.aida.agent;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.TraceIdHolder;
import com.aida.config.AidaProperties;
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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * backend → agent 的内部客户端：只走 REST + SSE，凭证用 X-Internal-Token（SPEC §5.3）。
 *
 * <p>M0 只有一个 echo 流式接口，用来证明"Spring Boot → Python → SSE"这条链路真的通了。</p>
 */
@Component
public class AgentClient {

    private static final Logger log = LoggerFactory.getLogger(AgentClient.class);

    private static final String HEADER_INTERNAL_TOKEN = "X-Internal-Token";

    private final AidaProperties props;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public AgentClient(AidaProperties props, ObjectMapper objectMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /**
     * 调用 agent 的回显流，逐条回调事件；调用方负责把事件转发出去。
     */
    public void streamEcho(String runId, String text, String traceId, Consumer<AgentEvent> consumer) {
        URI uri = URI.create(trimTrailingSlash(props.getAgent().getBaseUrl()) + props.getAgent().getEchoPath());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", runId);
        body.put("text", text);

        String json;
        try {
            json = objectMapper.writeValueAsString(body);
        } catch (Exception ex) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "请求体序列化失败");
        }

        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(props.getAgent().getTimeoutSec()))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .header(HEADER_INTERNAL_TOKEN, props.getAgent().getInternalToken())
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
                    // retry 等字段 M0 不需要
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
