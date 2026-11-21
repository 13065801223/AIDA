package com.aida.model.service;

import com.aida.config.AidaProperties;
import com.aida.model.domain.VisionProbeImage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 图片能力探测（M3.5）：由后端自己问模型"这张图里是什么字符"。
 *
 * <p>为什么放在服务端而不是让用户跑脚本：用户已经填好了 baseUrl 与 apiKey，
 * 再要求他去命令行跑探针、还要手工把结论写回数据库，等于把系统内部细节推给用户。
 * 这里用同一条密钥、同一个端点，一次 12 token 的请求就能定性。</p>
 *
 * <p>三态判定口径：</p>
 * <ul>
 *   <li><b>SUPPORTED</b>：2xx 且回答里出现了图上的随机字符（模型确实看见了）；</li>
 *   <li><b>UNSUPPORTED</b>：2xx 但答错（看不到图），或 4xx 明确说 content/image 不支持；</li>
 *   <li><b>UNKNOWN</b>：连不上/超时/401/429/5xx —— 这是"没测出来"，不能写进库里，
 *       否则用户会以为模型不支持图片。</li>
 * </ul>
 *
 * <p>失败冷却：端点不通时不要每次打开聊天页都等 6 秒重测，10 分钟内只试一次。</p>
 */
@Service
public class VisionProbeService {

    private static final Logger log = LoggerFactory.getLogger(VisionProbeService.class);

    /** 判定为"端点明确拒绝图片"的关键词（各家措辞不同，取交集最大的几个）。 */
    private static final List<String> REJECT_HINTS = List.of(
            "image", "vision", "multimodal", "image_url", "content type", "invalid content");
    /** 判定为"没测出来"的信号：凭证/限流/服务端错误与网络故障。 */
    private static final List<String> INCONCLUSIVE_HINTS = List.of(
            "unauthorized", "invalid api key", "authentication", "rate limit", "quota",
            "insufficient", "timeout", "timed out", "unavailable");

    private final ModelProviderService models;
    private final ObjectMapper objectMapper;
    private final AidaProperties props;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    /** providerId:model → 上次失败时间（epoch millis），用于失败冷却。 */
    private final Map<String, Long> lastFailure = new ConcurrentHashMap<>();

    public VisionProbeService(ModelProviderService models, ObjectMapper objectMapper,
                              AidaProperties props) {
        this.models = models;
        this.objectMapper = objectMapper;
        this.props = props;
    }

    /** 探测结论：state 为 SUPPORTED / UNSUPPORTED / UNKNOWN，detail 是给人看的原因。 */
    public record Result(String state, String detail) {

        public boolean conclusive() {
            return !"UNKNOWN".equals(state);
        }
    }

    /**
     * 探测并写库（只有结论明确时才写）。
     *
     * @throws com.aida.common.BizException 模型不存在
     */
    public Result probeAndSave(String providerId) {
        ModelProviderService.RuntimeModel model = models.runtimeOf(providerId);
        Result result = probe(model);
        String key = providerId + ":" + model.model();
        if (result.conclusive()) {
            models.updateCapability(providerId, result.state());
            lastFailure.remove(key);
        } else {
            lastFailure.put(key, System.currentTimeMillis());
        }
        log.info("图片能力探测：id={} model={} → {}（{}）",
                providerId, model.model(), result.state(), result.detail());
        return result;
    }

    /**
     * 自动探测（供 {@code /models/active} 调用）：未探测过才试，失败冷却期内直接跳过。
     *
     * <p>返回 null 表示"这次没有结论"，调用方沿用库里的状态。</p>
     */
    public Result probeIfNeeded(String providerId, String currentState, String modelName) {
        if (currentState != null && !currentState.isBlank()) {
            return null;
        }
        if (!props.getVision().isAutoProbe()) {
            return null;
        }
        String key = providerId + ":" + modelName;
        Long failedAt = lastFailure.get(key);
        long cooldown = Math.max(1, props.getVision().getFailureCooldownSec()) * 1000L;
        if (failedAt != null && System.currentTimeMillis() - failedAt < cooldown) {
            return null;
        }
        try {
            return probeAndSave(providerId);
        } catch (RuntimeException ex) {
            // 自动探测是"顺手做的"，它失败不该让聊天页打不开
            lastFailure.put(key, System.currentTimeMillis());
            log.warn("自动探测图片能力失败（已忽略）：id={} err={}", providerId, ex.toString());
            return null;
        }
    }

    Result probe(ModelProviderService.RuntimeModel model) {
        return probe(model, VisionProbeImage.random());
    }

    /** 可注入样本（单测用）：判定逻辑不该依赖随机字符具体是什么。 */
    Result probe(ModelProviderService.RuntimeModel model, VisionProbeImage.Probe sample) {
        if (model.baseUrl() == null || model.baseUrl().isBlank() || model.model() == null) {
            return new Result("UNKNOWN", "模型配置不完整（baseUrl / model 为空）");
        }
        String payload;
        try {
            payload = objectMapper.writeValueAsString(Map.of(
                    "model", model.model(),
                    "messages", List.of(Map.of("role", "user", "content", List.of(
                            Map.of("type", "text", "text", "图里是什么字符？只回答你看到的字符，不要解释。"),
                            Map.of("type", "image_url", "image_url", Map.of(
                                    "url", "data:image/png;base64,"
                                            + Base64.getEncoder().encodeToString(sample.png())))))),
                    "max_tokens", 64,
                    "temperature", 0,
                    "stream", false));
        } catch (Exception ex) {
            return new Result("UNKNOWN", "构造探测请求失败：" + ex.getMessage());
        }

        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(trimSlash(model.baseUrl()) + "/chat/completions"))
                    .timeout(Duration.ofSeconds(Math.max(2, props.getVision().getProbeTimeoutSec())))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + (model.apiKey() == null ? "" : model.apiKey()))
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
        } catch (IllegalArgumentException ex) {
            return new Result("UNKNOWN", "baseUrl 不是合法地址：" + model.baseUrl());
        }

        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new Result("UNKNOWN", "探测被中断");
        } catch (Exception ex) {
            return new Result("UNKNOWN", "端点不可达：" + ex.getClass().getSimpleName()
                    + (ex.getMessage() == null ? "" : " " + ex.getMessage()));
        }

        int status = response.statusCode();
        String body = response.body() == null ? "" : response.body();
        if (status / 100 == 2) {
            String answer = answerOf(body);
            // 空判断用原文：squash 只保留 ASCII，中文回答会被压成空串，
            // 用它判空会把"我看不到图片"误判成"模型没回答"
            if (answer.strip().isEmpty()) {
                // 空回答很常见：思考模型把预算花在推理上、或网关吞了 content。
                // 这属于"没测出来"，写成"不支持"会把用户的多模态模型判死。
                return new Result("UNKNOWN", "模型返回空内容"
                        + (truncated(body) ? "（max_tokens 被推理耗尽）" : "") + "，未能判定");
            }
            if (squash(answer).contains(squash(sample.expected()))) {
                return new Result("SUPPORTED", "模型正确读出了图上的字符 " + sample.expected());
            }
            if (truncated(body)) {
                return new Result("UNKNOWN", "回答被 max_tokens 截断，未能判定（回答：" + abbreviate(answer) + "）");
            }
            return new Result("UNSUPPORTED", "模型没有读出图上的字符（回答："
                    + abbreviate(answer) + "）");
        }
        String error = abbreviate(body);
        String lower = body.toLowerCase(Locale.ROOT);
        if (status / 100 == 4 && REJECT_HINTS.stream().anyMatch(lower::contains)) {
            return new Result("UNSUPPORTED", "端点拒绝图片输入（HTTP " + status + "）");
        }
        if (INCONCLUSIVE_HINTS.stream().anyMatch(lower::contains)) {
            return new Result("UNKNOWN", "端点返回 HTTP " + status + "（凭证/限流/服务问题）：" + error);
        }
        return new Result("UNKNOWN", "端点返回 HTTP " + status + "：" + error);
    }

    /**
     * 提取回答文本。
     *
     * <p>顺序：{@code content} → {@code reasoning_content} → {@code reasoning}。
     * 思考模型的正文经常为空、真正的输出在 reasoning 里（Kimi / DeepSeek-R 系列都这样），
     * 只看 content 会把"看懂了图"误判成"看不到图"。</p>
     */
    private String answerOf(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode message = root.path("choices").path(0).path("message");
            String content = textOf(message.path("content"));
            if (!content.isBlank()) {
                return content;
            }
            String reasoning = textOf(message.path("reasoning_content"));
            if (!reasoning.isBlank()) {
                return reasoning;
            }
            return textOf(message.path("reasoning"));
        } catch (Exception ex) {
            return "";
        }
    }

    /** content 可能是字符串，也可能是 parts 数组（多模态端点的两种写法）。 */
    private static String textOf(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isArray()) {
            StringBuilder builder = new StringBuilder();
            node.forEach(part -> {
                if (part.isTextual()) {
                    builder.append(part.asText());
                } else if ("text".equals(part.path("type").asText())) {
                    builder.append(part.path("text").asText(""));
                }
            });
            return builder.toString();
        }
        return "";
    }

    private static boolean truncated(String body) {
        return body != null && body.contains("\"length\"");
    }

    private static String squash(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (char ch : text.toUpperCase(Locale.ROOT).toCharArray()) {
            if ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) {
                builder.append(ch);
            }
        }
        return builder.toString();
    }

    private static String abbreviate(String text) {
        String value = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return value.length() > 160 ? value.substring(0, 160) + "…" : value;
    }

    private static String trimSlash(String base) {
        String value = base.trim();
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
