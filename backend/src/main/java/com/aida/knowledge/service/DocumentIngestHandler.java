package com.aida.knowledge.service;

import com.aida.agent.AgentClient;
import com.aida.config.AidaProperties;
import com.aida.internal.LocalEndpoint;
import com.aida.knowledge.domain.DocumentStatus;
import com.aida.knowledge.storage.FileStorage;
import com.aida.knowledge.store.FileObjectEntity;
import com.aida.knowledge.store.FileObjectMapper;
import com.aida.knowledge.store.KbDocumentEntity;
import com.aida.model.service.ModelProviderService;
import com.aida.taskbus.TaskBus;
import com.aida.taskbus.TaskHandler;
import com.aida.taskbus.TaskMessage;
import com.aida.taskbus.TaskSubscriber;
import com.aida.taskbus.TaskTopics;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * {@code kb.ingest} 处理器：把 "上传完成" 变成 "可检索"。
 *
 * <pre>
 * 领任务 -> PARSING（下载/定位文件）-> 调 agent（解析+切片+embedding+upsert）
 *        -> agent 分批回传切片文本 -> READY / FAILED
 * </pre>
 *
 * <p>三个刻意的选择：</p>
 * <ol>
 *   <li><b>解析在 agent 侧</b>：pypdf / python-docx / tree-sitter / embedding 客户端都在 Python，
 *       Java 再实现一遍等于两份逻辑、两套依赖；</li>
 *   <li><b>切片正文回传数据库</b>：向量库只是索引，正文必须可查（否则"点开出处"只能给个分数）；</li>
 *   <li><b>心跳续租</b>：500MB PDF 可能跑十几分钟，超过 {@code leaseSec} 会被判成孤儿重领，
 *       导致同一份文档被并行解析两遍。</li>
 * </ol>
 */
@Component
public class DocumentIngestHandler implements TaskSubscriber {

    private static final Logger log = LoggerFactory.getLogger(DocumentIngestHandler.class);

    private final IngestService ingest;
    private final FileObjectMapper files;
    private final FileStorage storage;
    private final AgentClient agentClient;
    private final ModelProviderService models;
    private final AidaProperties props;
    private final LocalEndpoint localEndpoint;
    private final TaskBus bus;
    private final ObjectMapper objectMapper;

    public DocumentIngestHandler(IngestService ingest, FileObjectMapper files, FileStorage storage,
                                 AgentClient agentClient, ModelProviderService models, AidaProperties props,
                                 LocalEndpoint localEndpoint, TaskBus bus, ObjectMapper objectMapper) {
        this.ingest = ingest;
        this.files = files;
        this.storage = storage;
        this.agentClient = agentClient;
        this.models = models;
        this.props = props;
        this.localEndpoint = localEndpoint;
        this.bus = bus;
        this.objectMapper = objectMapper;
    }

    @Override
    public String topic() {
        return TaskTopics.KB_INGEST;
    }

    @Override
    public TaskHandler handler() {
        return this::handle;
    }

    private void handle(TaskMessage message) throws Exception {
        Map<String, Object> payload = objectMapper.readValue(
                message.payload(), new TypeReference<Map<String, Object>>() {
                });
        String documentId = String.valueOf(payload.getOrDefault("documentId", ""));
        if (documentId.isBlank()) {
            throw new IllegalArgumentException("kb.ingest 负载缺少 documentId：" + message.payload());
        }
        KbDocumentEntity doc = ingest.require(documentId);
        // 已删 / 已就绪 / 正在跑：不重复处理。FAILED 允许重来（TaskBus 的重试路径）
        if (!DocumentStatus.PENDING.equals(doc.getStatus()) && !DocumentStatus.FAILED.equals(doc.getStatus())) {
            log.info("跳过解析：doc={} status={}", documentId, doc.getStatus());
            return;
        }
        if (!props.getKnowledge().isEnabled()) {
            ingest.markFailed(documentId, "知识库功能未启用（aida.knowledge.enabled=false）");
            return;
        }
        FileObjectEntity file = doc.getFileId() == null ? null : files.selectById(doc.getFileId());
        if (file == null) {
            ingest.markFailed(documentId, "源文件不存在或已删除");
            return;
        }
        ModelProviderService.RuntimeModel embedding = models.resolveForEmbedding();
        if (embedding == null) {
            // 配置问题重试也没用：直接失败并给出可执行的提示，不占 TaskBus 的重试名额
            ingest.markFailed(documentId, "未配置 embedding 模型（模型设置里加一条 purpose=embedding，"
                    + "或配 AIDA_KB_EMBED_MODEL）");
            return;
        }

        ingest.transition(documentId, DocumentStatus.PARSING, null);
        ingest.clearChunks(documentId);

        Path temp = null;
        ScheduledExecutorService heartbeat = heartbeatOf(message);
        try {
            Path prepared = tempDir().resolve(documentId + suffix(file.getName()));
            Path path = storage.materialize(file.getObjectKey(), prepared);
            // 本地模式返回的是原文件路径，不能删；MinIO 模式才需要在 finally 里清理副本
            if (!"LOCAL".equalsIgnoreCase(storage.mode())) {
                temp = prepared;
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("documentId", documentId);
            body.put("userId", doc.getUserId());
            body.put("path", path.toAbsolutePath().toString());
            body.put("fileName", file.getName());
            body.put("mime", file.getMime());
            body.put("sizeBytes", file.getSizeBytes());
            body.put("embedding", embeddingPayload(embedding));
            body.put("chunk", Map.of(
                    "tokens", props.getKnowledge().getChunkTokens(),
                    "overlap", props.getKnowledge().getChunkOverlap()));
            body.put("batchSize", props.getKnowledge().getEmbedBatch());
            body.put("retry", props.getKnowledge().getEmbedRetry());
            body.put("topK", props.getKnowledge().getSearchTopK());
            body.put("callbackBase", localEndpoint.baseUrl());
            body.put("progressPath", "/internal/v1/kb/documents/" + documentId + "/progress");
            body.put("chunksPath", "/internal/v1/kb/documents/" + documentId + "/chunks");

            Map<String, Object> response = agentClient.ingestDocument(body);
            String status = String.valueOf(response.getOrDefault("status", ""));
            if ("READY".equals(status)) {
                int chunks = (int) ingest.countChunks(documentId);
                int tokens = intOf(response.get("tokens"));
                ingest.markReady(documentId, chunks, tokens);
            } else {
                String error = String.valueOf(response.getOrDefault("error", "解析失败（agent 未给出原因）"));
                ingest.markFailed(documentId, error);
                // 抛出让 TaskBus 重试；重试时状态是 FAILED，允许重新进入 PARSING
                throw new IllegalStateException(error);
            }
        } catch (Exception ex) {
            // 文档可能在处理期间被删：此时不再改状态，也不能让异常掩盖原始错误
            try {
                if (!DocumentStatus.FAILED.equals(ingest.require(documentId).getStatus())) {
                    ingest.markFailed(documentId, ex.getClass().getSimpleName() + ": " + ex.getMessage());
                }
            } catch (Exception ignored) {
                log.info("文档已不存在，跳过失败状态回写：doc={}", documentId);
            }
            throw ex;
        } finally {
            if (heartbeat != null) {
                heartbeat.shutdownNow();
            }
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (Exception ex) {
                    log.debug("清理临时文件失败：{}", ex.toString());
                }
            }
        }
    }

    private Map<String, Object> embeddingPayload(ModelProviderService.RuntimeModel model) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("baseUrl", model.baseUrl());
        payload.put("apiKey", model.apiKey());
        payload.put("model", model.model());
        payload.put("dim", props.getKnowledge().getDim());
        return payload;
    }

    /** 每 1/3 租约续一次：足够早，且不会把 task_message 写得太频繁。 */
    private ScheduledExecutorService heartbeatOf(TaskMessage message) {
        long periodSec = Math.max(10, props.getTaskbus().getLeaseSec() / 3);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "kb-ingest-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(() -> bus.heartbeat(message), periodSec, periodSec, TimeUnit.SECONDS);
        return scheduler;
    }

    private Path tempDir() throws Exception {
        String configured = props.getKnowledge().getTempDir();
        Path dir = configured == null || configured.isBlank()
                ? Path.of(props.getDataDir() == null || props.getDataDir().isBlank()
                        ? System.getProperty("user.home") + "/.aida" : props.getDataDir())
                .resolve("tmp").resolve("kb")
                : Path.of(configured);
        Files.createDirectories(dir);
        return dir;
    }

    private static String suffix(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        return dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot).toLowerCase();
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
