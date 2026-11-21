package com.aida.knowledge.api;

import com.aida.common.Result;
import com.aida.knowledge.domain.DocumentStatus;
import com.aida.knowledge.service.IngestService;
import com.aida.knowledge.service.MemoryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * agent → backend 的内部回传（只允许回环 + 内部凭证，由 InternalAuthFilter 保证）。
 *
 * <p>为什么不把切片正文塞进 ingest 的最终响应：500MB PDF 的正文有几 MB，
 * 一次性回传既费内存，也让"前端看到处理到第几片"变成不可能。</p>
 */
@Tag(name = "内部-知识库")
@RestController
@RequestMapping("/internal/v1")
public class InternalKnowledgeController {

    private static final Logger log = LoggerFactory.getLogger(InternalKnowledgeController.class);

    private final IngestService ingest;
    private final MemoryService memories;

    public InternalKnowledgeController(IngestService ingest, MemoryService memories) {
        this.ingest = ingest;
        this.memories = memories;
    }

    /** 进度上报：PARSING / EMBEDDING（不会改变"谁在跑"的判断，纯展示）。 */
    @Operation(summary = "解析进度上报")
    @PostMapping("/kb/documents/{docId}/progress")
    public Result<Map<String, Object>> progress(@PathVariable String docId,
                                                @RequestBody Map<String, Object> body) {
        String target = String.valueOf(body.getOrDefault("status", "")).trim().toUpperCase();
        if (!DocumentStatus.PARSING.equals(target) && !DocumentStatus.EMBEDDING.equals(target)) {
            return Result.ok(Map.of("accepted", false, "reason", "只接受 PARSING / EMBEDDING"));
        }
        try {
            if (!target.equals(ingest.require(docId).getStatus())) {
                ingest.transition(docId, target, null);
            }
        } catch (RuntimeException ex) {
            // 进度是锦上添花：文档被删、状态已跳转都不该让整条流水线失败
            log.debug("进度上报被忽略：doc={} target={} err={}", docId, target, ex.toString());
            return Result.ok(Map.of("accepted", false));
        }
        return Result.ok(Map.of("accepted", true, "chunks", intOf(body.get("chunks"))));
    }

    /** 切片批量回传（每 100 条一批）。 */
    @Operation(summary = "切片批量回传")
    @PostMapping("/kb/documents/{docId}/chunks")
    public Result<Map<String, Object>> chunks(@PathVariable String docId,
                                              @RequestBody Map<String, Object> body) {
        String userId = String.valueOf(body.getOrDefault("userId", ""));
        Object raw = body.get("chunks");
        List<IngestService.ChunkInput> inputs = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    inputs.add(new IngestService.ChunkInput(
                            map.get("id") == null ? null : String.valueOf(map.get("id")),
                            intOf(map.get("seq")),
                            map.get("content") == null ? "" : String.valueOf(map.get("content")),
                            intOf(map.get("tokens")),
                            map.get("heading") == null ? null : String.valueOf(map.get("heading")),
                            map.get("vectorId") == null ? null : String.valueOf(map.get("vectorId"))));
                }
            }
        }
        int inserted = ingest.appendChunks(docId, userId, inputs);
        return Result.ok(Map.of("inserted", inserted, "received", inputs.size()));
    }

    /** 记忆沉淀（0~3 条/轮）。 */
    @Operation(summary = "长期记忆沉淀")
    @PostMapping("/memories")
    public Result<Map<String, Object>> saveMemories(@RequestBody Map<String, Object> body) {
        String userId = String.valueOf(body.getOrDefault("userId", ""));
        String sessionId = String.valueOf(body.getOrDefault("sessionId", ""));
        String runId = String.valueOf(body.getOrDefault("runId", ""));
        List<Map<String, Object>> items = new ArrayList<>();
        Object raw = body.get("items");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> typed = (Map<String, Object>) map;
                    items.add(typed);
                }
            }
        }
        int inserted = memories.save(userId, sessionId, runId, items);
        return Result.ok(Map.of("inserted", inserted));
    }

    /** 召回后累加命中，供淘汰策略排序。 */
    @Operation(summary = "记忆命中计数")
    @PostMapping("/memories/{memoryId}/hit")
    public Result<Map<String, Object>> hit(@PathVariable String memoryId) {
        memories.hit(memoryId);
        return Result.ok(Map.of("id", memoryId, "ok", true));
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
}
