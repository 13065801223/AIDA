package com.aida.knowledge.service;

import com.aida.agent.AgentClient;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Ulid;
import com.aida.config.AidaProperties;
import com.aida.knowledge.api.dto.DocumentDtos;
import com.aida.knowledge.store.KbChunkEntity;
import com.aida.knowledge.store.KbCitationEntity;
import com.aida.knowledge.store.KbCitationMapper;
import com.aida.knowledge.store.KbDocumentEntity;
import com.aida.model.service.ModelProviderService;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库的读写门面：文档列表、切片详情、引用、检索、删除。
 *
 * <p>检索本身在 agent 侧（向量库与 embedding 都在那边），这里只负责
 * "用哪个 userId 去查"——这个参数不能由前端传，必须来自登录态。</p>
 */
@Service
public class KnowledgeService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeService.class);

    private final IngestService ingest;
    private final KbCitationMapper citations;
    private final AgentClient agentClient;
    private final ModelProviderService models;
    private final AidaProperties props;

    public KnowledgeService(IngestService ingest, KbCitationMapper citations,
                            AgentClient agentClient, ModelProviderService models, AidaProperties props) {
        this.ingest = ingest;
        this.citations = citations;
        this.agentClient = agentClient;
        this.models = models;
        this.props = props;
    }

    // ------------------------------------------------------------------ 文档

    public List<DocumentDtos.DocumentView> list(String userId, int limit) {
        List<DocumentDtos.DocumentView> views = new ArrayList<>();
        for (KbDocumentEntity doc : ingest.list(userId, limit)) {
            views.add(view(doc));
        }
        return views;
    }

    public DocumentDtos.DocumentView get(String docId, String userId) {
        return view(ingest.require(docId, userId));
    }

    @Transactional
    public void delete(String docId, String userId) {
        ingest.softDelete(docId, userId, userId);
        // 向量是派生数据：删掉点，检索侧还有 active / del_status 兜底
        agentClient.forgetDocument(docId, userId);
    }

    public DocumentDtos.ChunkPage chunks(String docId, String userId, int offset, int limit) {
        KbDocumentEntity doc = ingest.require(docId, userId);
        List<DocumentDtos.ChunkView> views = new ArrayList<>();
        for (KbChunkEntity row : ingest.listChunks(docId, offset, limit)) {
            views.add(chunkView(row, doc.getName()));
        }
        return new DocumentDtos.ChunkPage(views, ingest.countChunks(docId));
    }

    public DocumentDtos.ChunkView chunk(String chunkId, String userId) {
        KbChunkEntity row = ingest.requireChunk(chunkId, userId);
        KbDocumentEntity doc = ingest.require(row.getDocId());
        return chunkView(row, doc.getName());
    }

    // ------------------------------------------------------------------ 检索

    public DocumentDtos.SearchResponse search(String userId, String query, int topN) {
        if (query == null || query.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "检索词不能为空");
        }
        ModelProviderService.RuntimeModel embedding = models.resolveForEmbedding();
        if (embedding == null) {
            throw new BizException(ErrorCode.KB_EMBEDDING_NOT_CONFIGURED);
        }
        int limit = topN > 0 ? topN : props.getKnowledge().getSearchTopN();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userId", userId);
        body.put("query", query);
        body.put("topN", limit);
        body.put("topK", props.getKnowledge().getSearchTopK());
        body.put("embedding", embeddingPayload(embedding));
        // 集合名前缀必须一起下发：换了前缀还按默认值查，结果会"什么都搜不到"
        body.put("knowledge", Map.of("collectionPrefix", props.getKnowledge().getCollectionPrefix()));
        Map<String, Object> response = agentClient.searchKnowledge(body);
        List<DocumentDtos.SearchHit> hits = new ArrayList<>();
        Object raw = response.get("hits");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    hits.add(new DocumentDtos.SearchHit(
                            text(map.get("docId")), text(map.get("docName")), text(map.get("chunkId")),
                            intOf(map.get("seq")), doubleOf(map.get("score")), text(map.get("quote"))));
                }
            }
        }
        return new DocumentDtos.SearchResponse(query, hits, limit);
    }

    // ------------------------------------------------------------------ 引用

    @Transactional
    public int saveCitations(String runId, String sessionId, String userId, List<Map<String, Object>> items) {
        if (runId == null || runId.isBlank() || items == null) {
            return 0;
        }
        // 同一条 run 重放（SSE 重连、事件重投）不该插出两份引用
        List<KbCitationEntity> existing = citations.selectList(Wrappers.<KbCitationEntity>lambdaQuery()
                .eq(KbCitationEntity::getRunId, runId));
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (KbCitationEntity row : existing) {
            seen.add(row.getChunkId());
        }
        int inserted = 0;
        for (Map<String, Object> item : items) {
            String chunkId = text(item.get("chunkId"));
            if (chunkId.isBlank() || !seen.add(chunkId)) {
                continue;
            }
            KbCitationEntity row = new KbCitationEntity();
            row.setId(Ulid.next());
            row.setRunId(runId);
            row.setSessionId(sessionId);
            row.setUserId(userId);
            row.setDocId(text(item.get("docId")));
            row.setDocName(trim(text(item.get("docName")), 255));
            row.setChunkId(chunkId);
            row.setSeq(intOf(item.get("seq")));
            row.setScore(doubleOf(item.get("score")));
            row.setQuote(trim(text(item.get("quote")), 1000));
            row.setCreatedAt(now());
            row.setUpdatedAt(now());
            citations.insert(row);
            inserted++;
        }
        if (inserted > 0) {
            log.info("引用已落库：run={} 条数={}", runId, inserted);
        }
        return inserted;
    }

    public List<DocumentDtos.CitationView> citationsOfSession(String sessionId, String userId) {
        List<KbCitationEntity> rows = citations.selectList(Wrappers.<KbCitationEntity>lambdaQuery()
                .eq(KbCitationEntity::getSessionId, sessionId)
                .eq(KbCitationEntity::getUserId, userId)
                .orderByAsc(KbCitationEntity::getCreatedAt)
                .orderByDesc(KbCitationEntity::getScore)
                .last("LIMIT 200"));
        List<DocumentDtos.CitationView> views = new ArrayList<>(rows.size());
        for (KbCitationEntity row : rows) {
            views.add(new DocumentDtos.CitationView(row.getRunId(), row.getDocId(), row.getDocName(),
                    row.getChunkId(), row.getSeq() == null ? 0 : row.getSeq(),
                    row.getScore() == null ? 0 : row.getScore(), row.getQuote()));
        }
        return views;
    }

    // ------------------------------------------------------------------ 辅助

    public Map<String, Object> embeddingPayload(ModelProviderService.RuntimeModel model) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("baseUrl", model.baseUrl());
        payload.put("apiKey", model.apiKey());
        payload.put("model", model.model());
        payload.put("dim", props.getKnowledge().getDim());
        return payload;
    }

    private DocumentDtos.DocumentView view(KbDocumentEntity doc) {
        return new DocumentDtos.DocumentView(doc.getId(), doc.getName(), doc.getMime(),
                doc.getSizeBytes() == null ? 0 : doc.getSizeBytes(), doc.getStatus(), doc.getError(),
                doc.getChunkCount() == null ? 0 : doc.getChunkCount(),
                doc.getTokenCount() == null ? 0 : doc.getTokenCount(),
                doc.getCollection(), doc.getVectorModel(), doc.getDim() == null ? 0 : doc.getDim(),
                doc.getSource(), doc.getFileId(),
                doc.getCreatedAt() == null ? null : doc.getCreatedAt().toString(),
                doc.getFinishedAt() == null ? null : doc.getFinishedAt().toString());
    }

    private DocumentDtos.ChunkView chunkView(KbChunkEntity row, String docName) {
        return new DocumentDtos.ChunkView(row.getId(), row.getDocId(), docName,
                row.getSeq() == null ? 0 : row.getSeq(), row.getContent(),
                row.getTokens() == null ? 0 : row.getTokens(), row.getHeading());
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String trim(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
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

    private static double doubleOf(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return value == null ? 0 : Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
