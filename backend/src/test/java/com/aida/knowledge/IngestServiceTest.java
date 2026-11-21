package com.aida.knowledge;

import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.config.AidaProperties;
import com.aida.knowledge.service.IngestService;
import com.aida.knowledge.store.KbChunkEntity;
import com.aida.knowledge.store.KbChunkMapper;
import com.aida.knowledge.store.KbDocumentEntity;
import com.aida.knowledge.store.KbDocumentMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 切片落库的幂等与软删。
 *
 * <p>TaskBus 会重投：同一批切片可能被处理两次。按 (docId, seq) 判重是"解析确定性"
 * 带来的可直接依赖的性质——同一 seq 的内容必然相同，重复写入只会浪费一次 insert。</p>
 */
class IngestServiceTest {

    private KbDocumentMapper documents;
    private KbChunkMapper chunks;
    private SoftDeleteService softDelete;
    private IngestService service;

    @BeforeEach
    void setUp() {
        documents = mock(KbDocumentMapper.class);
        chunks = mock(KbChunkMapper.class);
        softDelete = mock(SoftDeleteService.class);
        service = new IngestService(documents, chunks, softDelete, new AidaProperties());
    }

    @Test
    @DisplayName("同一 seq 重复回传只插一次，且主键用 agent 给的 id")
    void appendChunksIsIdempotent() {
        KbChunkEntity existing = new KbChunkEntity();
        existing.setId("01EXISTING");
        existing.setSeq(0);
        when(chunks.selectList(any())).thenReturn(List.of(existing));

        int inserted = service.appendChunks("doc1", "u1", List.of(
                new IngestService.ChunkInput("01CHUNK1", 0, "第一片", 10, "标题", "uuid-1"),
                new IngestService.ChunkInput("01CHUNK2", 1, "第二片", 12, null, "uuid-2")));

        assertThat(inserted).isEqualTo(1);
        ArgumentCaptor<KbChunkEntity> captor = ArgumentCaptor.forClass(KbChunkEntity.class);
        verify(chunks).insert(captor.capture());
        assertThat(captor.getValue().getId()).isEqualTo("01CHUNK2");
        assertThat(captor.getValue().getVectorId()).isEqualTo("uuid-2");
        assertThat(captor.getValue().getUserId()).isEqualTo("u1");
    }

    @Test
    @DisplayName("重解析前清旧切片：软删而不是物理删")
    void clearChunksSoftDeletes() {
        KbChunkEntity row = new KbChunkEntity();
        row.setId("01OLD");
        when(chunks.selectList(any())).thenReturn(List.of(row));

        assertThat(service.clearChunks("doc1")).isEqualTo(1);
        verify(softDelete).markDeleted(eq(SoftDeleteTable.KB_CHUNK), eq("01OLD"), any());
    }

    @Test
    @DisplayName("删文档：文档与切片都软删，语义保留可追溯")
    void softDeleteDocumentCascadesChunks() {
        KbDocumentEntity doc = new KbDocumentEntity();
        doc.setId("doc1");
        doc.setUserId("u1");
        when(documents.selectById("doc1")).thenReturn(doc);
        KbChunkEntity row = new KbChunkEntity();
        row.setId("c1");
        when(chunks.selectList(any())).thenReturn(List.of(row));

        int removed = service.softDelete("doc1", "u1", "u1");

        assertThat(removed).isEqualTo(1);
        verify(softDelete).markDeleted(eq(SoftDeleteTable.KB_DOCUMENT), eq("doc1"), eq("u1"));
        verify(softDelete).markDeleted(eq(SoftDeleteTable.KB_CHUNK), eq("c1"), eq("u1"));
    }

    @Test
    @DisplayName("markReady 写入切片数与 token 数，并清掉旧错误")
    void markReadyClearsError() {
        KbDocumentEntity doc = new KbDocumentEntity();
        doc.setId("doc1");
        doc.setStatus("EMBEDDING");
        doc.setError("上一次失败");
        when(documents.selectById("doc1")).thenReturn(doc);

        service.markReady("doc1", 12, 3456);

        assertThat(doc.getStatus()).isEqualTo("READY");
        assertThat(doc.getChunkCount()).isEqualTo(12);
        assertThat(doc.getTokenCount()).isEqualTo(3456);
        assertThat(doc.getError()).isNull();
        verify(documents).updateById(doc);
    }

    @Test
    @DisplayName("失败信息截断到 1000 字符（列宽有限，不能让整条落库失败）")
    void markFailedTruncates() {
        KbDocumentEntity doc = new KbDocumentEntity();
        doc.setId("doc1");
        doc.setStatus("PARSING");
        when(documents.selectById("doc1")).thenReturn(doc);

        service.markFailed("doc1", "x".repeat(3000));

        assertThat(doc.getError()).hasSize(1000);
    }
}
