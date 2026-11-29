package com.aida.knowledge.api;

import com.aida.common.Result;
import com.aida.rbac.PermissionCode;
import com.aida.knowledge.api.dto.DocumentDtos;
import com.aida.knowledge.service.KnowledgeService;
import com.aida.knowledge.service.MemoryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.Authentication;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 知识库管理与检索（M3）。
 *
 * <p>所有接口的 {@code userId} 都来自登录态，前端没有任何入口传自己的 id——
 * 多用户隔离靠这一条落地，而不是靠每个查询自己记得加条件。</p>
 */
@Tag(name = "知识库")
@RestController
@RequestMapping("/api/v1/knowledge")
@PreAuthorize("hasAuthority('" + PermissionCode.KNOWLEDGE_READ + "')")
public class KnowledgeController {

    private final KnowledgeService knowledge;
    private final MemoryService memories;

    public KnowledgeController(KnowledgeService knowledge, MemoryService memories) {
        this.knowledge = knowledge;
        this.memories = memories;
    }

    @Operation(summary = "文档列表（含状态与进度）")
    @GetMapping("/documents")
    public Result<List<DocumentDtos.DocumentView>> documents(@RequestParam(defaultValue = "100") int limit,
                                                             Authentication authentication) {
        return Result.ok(knowledge.list(user(authentication), limit));
    }

    @Operation(summary = "文档详情")
    @GetMapping("/documents/{docId}")
    public Result<DocumentDtos.DocumentView> document(@PathVariable String docId, Authentication authentication) {
        return Result.ok(knowledge.get(docId, user(authentication)));
    }

    @Operation(summary = "文档切片（分页，原文定位用）")
    @GetMapping("/documents/{docId}/chunks")
    public Result<DocumentDtos.ChunkPage> chunks(@PathVariable String docId,
                                                 @RequestParam(defaultValue = "0") int offset,
                                                 @RequestParam(defaultValue = "20") int limit,
                                                 Authentication authentication) {
        return Result.ok(knowledge.chunks(docId, user(authentication), offset, Math.min(limit, 100)));
    }

    @Operation(summary = "单个切片原文（引用点击后定位）")
    @GetMapping("/chunks/{chunkId}")
    public Result<DocumentDtos.ChunkView> chunk(@PathVariable String chunkId, Authentication authentication) {
        return Result.ok(knowledge.chunk(chunkId, user(authentication)));
    }

    @Operation(summary = "删除文档（软删 + 清向量）")
    @DeleteMapping("/documents/{docId}")

    @PreAuthorize("hasAuthority('" + PermissionCode.KNOWLEDGE_WRITE + "')")
    public Result<Map<String, Object>> delete(@PathVariable String docId, Authentication authentication) {
        String user = user(authentication);
        knowledge.delete(docId, user);
        return Result.ok(Map.of("id", docId, "deleted", true));
    }

    @Operation(summary = "会话里所有回答的引用（按 run 分组由前端做）")
    @GetMapping("/sessions/{sessionId}/citations")
    public Result<List<DocumentDtos.CitationView>> citations(@PathVariable String sessionId,
                                                             Authentication authentication) {
        return Result.ok(knowledge.citationsOfSession(sessionId, user(authentication)));
    }

    @Operation(summary = "知识库检索（带 userId 过滤）")
    @PostMapping("/search")
    public Result<DocumentDtos.SearchResponse> search(@RequestBody SearchRequest request,
                                                      Authentication authentication) {
        return Result.ok(knowledge.search(user(authentication), request.query(),
                request.topN() == null ? 0 : request.topN()));
    }

    @Operation(summary = "长期记忆列表（排障与验收用）")
    @GetMapping("/memories")
    public Result<List<Map<String, Object>>> memories(@RequestParam(defaultValue = "50") int limit,
                                                      Authentication authentication) {
        return Result.ok(memories.list(user(authentication), limit));
    }

    public record SearchRequest(String query, Integer topN) {
    }

    private static String user(Authentication authentication) {
        return authentication == null ? "" : authentication.getName();
    }
}
