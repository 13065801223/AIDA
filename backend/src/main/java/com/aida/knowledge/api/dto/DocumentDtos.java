package com.aida.knowledge.api.dto;

import java.util.List;

/** 知识库文档/切片/引用的对外视图。 */
public final class DocumentDtos {

    private DocumentDtos() {
    }

    public record DocumentView(
            String id,
            String name,
            String mime,
            long sizeBytes,
            String status,
            String error,
            int chunkCount,
            int tokenCount,
            String collection,
            String vectorModel,
            int dim,
            String source,
            String fileId,
            String createdAt,
            String finishedAt
    ) {
    }

    public record ChunkView(
            String id,
            String docId,
            String docName,
            int seq,
            String content,
            int tokens,
            String heading
    ) {
    }

    public record ChunkPage(List<ChunkView> items, long total) {
    }

    /** 回答里的一条"出处"：文档名 + 片段 + 分数。 */
    public record CitationView(
            String runId,
            String docId,
            String docName,
            String chunkId,
            int seq,
            double score,
            String quote
    ) {
    }

    public record SearchHit(
            String docId,
            String docName,
            String chunkId,
            int seq,
            double score,
            String quote
    ) {
    }

    public record SearchResponse(String query, List<SearchHit> hits, int topK) {
    }
}
