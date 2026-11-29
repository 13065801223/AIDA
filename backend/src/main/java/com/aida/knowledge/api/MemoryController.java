package com.aida.knowledge.api;

import com.aida.agent.AgentClient;
import com.aida.chat.service.ConversationService;
import com.aida.chat.store.ChatSessionEntity;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.common.audit.AuditService;
import com.aida.knowledge.service.CompactionEventService;
import com.aida.knowledge.service.MemoryService;
import com.aida.knowledge.store.AgentMemoryEntity;
import com.aida.rbac.PermissionCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 记忆与上下文（M5-P3 记忆管理界面）。
 *
 * <p>三块内容放在同一个页面而不是三个页面：它们回答的是同一个问题——
 * "模型为什么会这样回答"。长期记忆决定它"记得什么"，压缩记录决定它
 * "还看得见什么"，任务卡决定它"不能忘什么"。</p>
 */
@Tag(name = "记忆与上下文")
@RestController
@RequestMapping("/api/v1/memory")
@PreAuthorize("hasAuthority('" + PermissionCode.MEMORY_READ + "')")
public class MemoryController {

    private final MemoryService memories;
    private final CompactionEventService compactions;
    private final ConversationService conversations;
    private final AgentClient agentClient;
    private final AuditService audit;
    private final ObjectMapper objectMapper;

    public MemoryController(MemoryService memories, CompactionEventService compactions,
                            ConversationService conversations, AgentClient agentClient,
                            AuditService audit, ObjectMapper objectMapper) {
        this.memories = memories;
        this.compactions = compactions;
        this.conversations = conversations;
        this.agentClient = agentClient;
        this.audit = audit;
        this.objectMapper = objectMapper;
    }

    @Operation(summary = "长期记忆列表（按类型过滤 / 内容搜索）")
    @GetMapping("/items")
    public Result<Map<String, Object>> items(@RequestParam(required = false) String kind,
                                             @RequestParam(required = false) String q,
                                             @RequestParam(defaultValue = "100") int limit,
                                             @RequestParam(defaultValue = "0") int offset,
                                             Authentication authentication) {
        String userId = user(authentication);
        List<Map<String, Object>> rows = memories.list(userId, kind, q, limit, offset);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", rows);
        body.put("stats", memories.stats(userId));
        return Result.ok(body);
    }

    @Operation(summary = "记忆统计（分组计数 + pin 数量）")
    @GetMapping("/stats")
    public Result<Map<String, Object>> stats(Authentication authentication) {
        return Result.ok(memories.stats(user(authentication)));
    }

    @Operation(summary = "固定 / 取消固定（pin 后不参与淘汰）")
    @PutMapping("/items/{id}/pin")
    @PreAuthorize("hasAuthority('" + PermissionCode.MEMORY_WRITE + "')")
    public Result<Map<String, Object>> pin(@PathVariable String id,
                                           @RequestBody(required = false) PinRequest request,
                                           Authentication authentication) {
        boolean pinned = request == null || request.pinned() == null || request.pinned();
        String userId = user(authentication);
        Map<String, Object> view = memories.pin(userId, id, pinned);
        audit.record(userId, pinned ? "MEMORY_PIN" : "MEMORY_UNPIN", id, Map.of());
        return Result.ok(view);
    }

    @Operation(summary = "删除记忆（软删 + 清向量）")
    @DeleteMapping("/items/{id}")
    @PreAuthorize("hasAuthority('" + PermissionCode.MEMORY_WRITE + "')")
    public Result<Map<String, Object>> delete(@PathVariable String id, Authentication authentication) {
        String userId = user(authentication);
        AgentMemoryEntity removed = memories.delete(userId, id, userId);
        // 向量不清掉的话，下一次召回还会把刚删的记忆取回来
        if (removed.getVectorId() != null && !removed.getVectorId().isBlank()) {
            agentClient.forgetMemories(List.of(removed.getVectorId()), userId);
        }
        audit.record(userId, "MEMORY_DELETE", id, Map.of("kind", String.valueOf(removed.getKind())));
        return Result.ok(Map.of("id", id, "deleted", true));
    }

    @Operation(summary = "压缩记录列表（可按会话过滤）")
    @GetMapping("/compactions")
    public Result<List<Map<String, Object>>> compactions(@RequestParam(required = false) String sessionId,
                                                         @RequestParam(defaultValue = "50") int limit,
                                                         @RequestParam(defaultValue = "0") int offset,
                                                         Authentication authentication) {
        String userId = user(authentication);
        if (sessionId != null && !sessionId.isBlank()) {
            // 跨用户查别人的压缩记录同样是越权，先过会话归属
            conversations.requireSession(sessionId, userId);
        }
        return Result.ok(compactions.list(userId, sessionId, limit, offset));
    }

    @Operation(summary = "压缩记录详情（压缩前/后对照）")
    @GetMapping("/compactions/{id}")
    public Result<Map<String, Object>> compaction(@PathVariable String id, Authentication authentication) {
        return Result.ok(compactions.get(user(authentication), id));
    }

    @Operation(summary = "会话的任务卡（不可压缩约束）")
    @GetMapping("/task-card")
    public Result<Map<String, Object>> taskCard(@RequestParam String sessionId, Authentication authentication) {
        ChatSessionEntity session = conversations.taskCardOf(sessionId, user(authentication));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("title", session.getTitle());
        body.put("updatedAt", session.getTaskCardAt());
        body.put("taskCard", parse(session.getTaskCard()));
        return Result.ok(body);
    }

    private Object parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception ex) {
            return Map.of("raw", json);
        }
    }

    private static String user(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return String.valueOf(authentication.getName());
    }

    public record PinRequest(Boolean pinned) {
    }
}
