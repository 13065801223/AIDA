package com.aida.knowledge.service;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Ulid;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.config.AidaProperties;
import com.aida.knowledge.domain.DocumentStatus;
import com.aida.knowledge.store.KbChunkEntity;
import com.aida.knowledge.store.KbChunkMapper;
import com.aida.knowledge.store.KbDocumentEntity;
import com.aida.knowledge.store.KbDocumentMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * 文档流水线的状态与切片落库（SPEC §12.2）。
 *
 * <p>切片由 agent 分批 POST 回来（而不是在最终响应里一次性返回）：500MB PDF 的
 * 正文可能有几 MB，一次性回传既费内存，也没法让前端看到"已经处理到第几片"。</p>
 */
@Service
public class IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);

    private final KbDocumentMapper documents;
    private final KbChunkMapper chunks;
    private final SoftDeleteService softDelete;
    private final AidaProperties props;

    public IngestService(KbDocumentMapper documents, KbChunkMapper chunks,
                         SoftDeleteService softDelete, AidaProperties props) {
        this.documents = documents;
        this.chunks = chunks;
        this.softDelete = softDelete;
        this.props = props;
    }

    /**
     * 一个切片的输入。
     *
     * <p>{@code id} 由 agent 生成并**直接作为主键**：向量 payload 里的 chunkId 就是它，
     * 引用要能按这个 id 查回原文。两边各生成一个 id 的话，"点开出处"永远查不到。</p>
     */
    public record ChunkInput(String id, int seq, String content, int tokens, String heading, String vectorId) {
    }

    // ------------------------------------------------------------------ 状态

    @Transactional
    public void transition(String docId, String target, String error) {
        KbDocumentEntity doc = require(docId);
        String previous = doc.getStatus();
        DocumentStatus.requireMove(previous, target);
        doc.setStatus(target);
        doc.setUpdatedAt(now());
        if (error != null) {
            doc.setError(error.length() > 1000 ? error.substring(0, 1000) : error);
        }
        if (DocumentStatus.PARSING.equals(target) && doc.getStartedAt() == null) {
            doc.setStartedAt(now());
        }
        if (DocumentStatus.READY.equals(target)) {
            doc.setFinishedAt(now());
            doc.setError(null);
        }
        documents.updateById(doc);
        log.info("文档状态：doc={} {} -> {}", docId, previous, target);
    }

    /** 记录向量落位信息（READY 之前调用）。 */
    public void bindVector(String docId, String collection, String model, int dim) {
        KbDocumentEntity doc = require(docId);
        doc.setCollection(collection);
        doc.setVectorModel(model);
        doc.setDim(dim);
        doc.setUpdatedAt(now());
        documents.updateById(doc);
    }

    public void markReady(String docId, int chunkCount, int tokenCount) {
        KbDocumentEntity doc = require(docId);
        doc.setChunkCount(chunkCount);
        doc.setTokenCount(tokenCount);
        doc.setStatus(DocumentStatus.READY);
        doc.setFinishedAt(now());
        doc.setError(null);
        doc.setUpdatedAt(now());
        documents.updateById(doc);
        log.info("文档就绪：doc={} chunks={} tokens={}", docId, chunkCount, tokenCount);
    }

    public void markFailed(String docId, String error) {
        KbDocumentEntity doc = require(docId);
        doc.setStatus(DocumentStatus.FAILED);
        doc.setError(error == null ? "未知错误" : (error.length() > 1000 ? error.substring(0, 1000) : error));
        doc.setFinishedAt(now());
        doc.setUpdatedAt(now());
        documents.updateById(doc);
        log.warn("文档失败：doc={} err={}", docId, error);
    }

    // ------------------------------------------------------------------ 切片

    /** 重新解析前先清掉旧切片（软删：保留"曾经有过哪些片段"的轨迹）。 */
    @Transactional
    public int clearChunks(String docId) {
        List<KbChunkEntity> existing = chunks.selectList(Wrappers.<KbChunkEntity>lambdaQuery()
                .eq(KbChunkEntity::getDocId, docId));
        for (KbChunkEntity row : existing) {
            softDelete.markDeleted(SoftDeleteTable.KB_CHUNK, row.getId(), SoftDeleteService.SYSTEM_OPERATOR);
        }
        return existing.size();
    }

    /**
     * 追加一批切片。
     *
     * <p>幂等口径：按 (docId, seq) 判重——TaskBus 重投同一批时不会插出两份，
     * 因为解析是确定性过程，同一 seq 的内容必然相同。</p>
     *
     * @return 实际新增条数
     */
    @Transactional
    public int appendChunks(String docId, String userId, List<ChunkInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return 0;
        }
        List<KbChunkEntity> existing = chunks.selectList(Wrappers.<KbChunkEntity>lambdaQuery()
                .eq(KbChunkEntity::getDocId, docId));
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        for (KbChunkEntity row : existing) {
            seen.add(row.getSeq());
        }
        List<KbChunkEntity> insert = new ArrayList<>();
        for (ChunkInput input : inputs) {
            if (input == null || input.seq() < 0 || input.content() == null || input.content().isBlank()) {
                continue;
            }
            if (!seen.add(input.seq())) {
                continue;
            }
            KbChunkEntity row = new KbChunkEntity();
            // 主键用 agent 给的 id（与向量 payload、引用里的 chunkId 同一个值）
            row.setId(input.id() == null || input.id().isBlank() || input.id().length() > 26
                    ? Ulid.next() : input.id());
            row.setDocId(docId);
            row.setUserId(userId);
            row.setSeq(input.seq());
            row.setContent(input.content());
            row.setTokens(Math.max(0, input.tokens()));
            row.setHeading(trim(input.heading(), 200));
            // point id 与行 id 同一个值：删文档时两边用同一个号对账
            row.setVectorId(input.vectorId() == null || input.vectorId().isBlank()
                    ? row.getId() : input.vectorId());
            row.setCreatedAt(now());
            row.setUpdatedAt(now());
            insert.add(row);
        }
        for (KbChunkEntity row : insert) {
            chunks.insert(row);
        }
        return insert.size();
    }

    public List<KbChunkEntity> listChunks(String docId, int offset, int limit) {
        return chunks.selectList(Wrappers.<KbChunkEntity>lambdaQuery()
                .eq(KbChunkEntity::getDocId, docId)
                .orderByAsc(KbChunkEntity::getSeq)
                .last("LIMIT " + Math.max(1, limit) + " OFFSET " + Math.max(0, offset)));
    }

    public long countChunks(String docId) {
        return chunks.selectCount(Wrappers.<KbChunkEntity>lambdaQuery()
                .eq(KbChunkEntity::getDocId, docId));
    }

    public KbChunkEntity requireChunk(String chunkId, String userId) {
        KbChunkEntity row = chunks.selectById(chunkId);
        if (row == null) {
            throw new BizException(ErrorCode.KB_CHUNK_NOT_FOUND);
        }
        if (userId != null && !userId.isBlank() && !userId.equals(row.getUserId())) {
            throw new BizException(ErrorCode.KB_CHUNK_NOT_FOUND);
        }
        return row;
    }

    // ------------------------------------------------------------------ 读

    public KbDocumentEntity require(String docId) {
        KbDocumentEntity doc = documents.selectById(docId);
        if (doc == null) {
            throw new BizException(ErrorCode.KB_DOCUMENT_NOT_FOUND);
        }
        return doc;
    }

    public KbDocumentEntity require(String docId, String userId) {
        KbDocumentEntity doc = require(docId);
        if (userId != null && !userId.isBlank() && !userId.equals(doc.getUserId())) {
            throw new BizException(ErrorCode.KB_DOCUMENT_NOT_FOUND);
        }
        return doc;
    }

    public List<KbDocumentEntity> list(String userId, int limit) {
        return documents.selectList(Wrappers.<KbDocumentEntity>lambdaQuery()
                .eq(KbDocumentEntity::getUserId, userId)
                .orderByDesc(KbDocumentEntity::getCreatedAt)
                .last("LIMIT " + Math.max(1, Math.min(limit, 200))));
    }

    /** 软删文档：元数据与切片都保留（del_status=1），可追溯"这份资料被谁删了"。 */
    @Transactional
    public int softDelete(String docId, String userId, String operator) {
        KbDocumentEntity doc = require(docId, userId);
        softDelete.markDeleted(SoftDeleteTable.KB_DOCUMENT, doc.getId(), operator);
        int removed = 0;
        for (KbChunkEntity row : chunks.selectList(Wrappers.<KbChunkEntity>lambdaQuery()
                .eq(KbChunkEntity::getDocId, docId))) {
            softDelete.markDeleted(SoftDeleteTable.KB_CHUNK, row.getId(), operator);
            removed++;
        }
        log.info("文档已软删：doc={} chunks={} by={}", docId, removed, operator);
        return removed;
    }

    public int configuredDim() {
        return Math.max(1, props.getKnowledge().getDim());
    }

    private static String trim(String value, int max) {
        if (value == null) {
            return null;
        }
        String text = value.trim();
        return text.length() > max ? text.substring(0, max) : text;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
