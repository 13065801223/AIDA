package com.aida.chat.api;

import com.aida.chat.store.ChatMessageEntity;
import com.aida.chat.store.ChatSessionEntity;
import com.aida.chat.service.ConversationService;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 会话接口（SPEC §5.1）：列表 / 新建 / 历史消息 / 删除（软删）。
 */
@Tag(name = "会话")
@RestController
@RequestMapping("/api/v1/sessions")
public class SessionController {

    private final ConversationService conversationService;

    public SessionController(ConversationService conversationService) {
        this.conversationService = conversationService;
    }

    @Operation(summary = "会话列表")
    @GetMapping
    public Result<List<SessionView>> list(@RequestParam(defaultValue = "50") int limit,
                                          Authentication authentication) {
        String user = requireUser(authentication);
        return Result.ok(conversationService.listSessions(user, limit).stream().map(this::toView).toList());
    }

    @Operation(summary = "新建会话")
    @PostMapping
    public Result<SessionView> create(@Valid @RequestBody(required = false) CreateSessionRequest request,
                                      Authentication authentication) {
        String user = requireUser(authentication);
        String title = request == null ? null : request.title();
        return Result.ok(toView(conversationService.createSession(user, title, "WEB")));
    }

    @Operation(summary = "会话历史消息（按 seq 游标）")
    @GetMapping("/{id}/messages")
    public Result<MessagePage> messages(@PathVariable String id,
                                        @RequestParam(defaultValue = "0") long afterSeq,
                                        @RequestParam(defaultValue = "200") int limit,
                                        Authentication authentication) {
        String user = requireUser(authentication);
        conversationService.requireSession(id, user);
        List<ChatMessageEntity> rows = conversationService.listMessages(id, afterSeq, limit);
        List<MessageView> items = rows.stream().map(this::toView).toList();
        long lastSeq = rows.isEmpty() ? afterSeq : rows.get(rows.size() - 1).getSeq();
        return Result.ok(new MessagePage(items, lastSeq, items.size() >= limit));
    }

    @Operation(summary = "删除会话（软删，连带消息）")
    @DeleteMapping("/{id}")
    public Result<DeleteResult> delete(@PathVariable String id, Authentication authentication) {
        String user = requireUser(authentication);
        conversationService.deleteSession(id, user, user);
        return Result.ok(new DeleteResult(id, true));
    }

    private String requireUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return String.valueOf(authentication.getName());
    }

    private SessionView toView(ChatSessionEntity entity) {
        return new SessionView(entity.getId(), entity.getTitle(), entity.getEntry(),
                entity.getStatus(), entity.getLastMessageAt(), entity.getCreatedAt());
    }

    private MessageView toView(ChatMessageEntity entity) {
        return new MessageView(entity.getId(), entity.getRunId(), entity.getSeq(), entity.getRole(),
                entity.getContent(), entity.getContentType(), entity.getCreatedAt());
    }

    public record CreateSessionRequest(@Size(max = 200) String title) {
    }

    public record SessionView(String id, String title, String entry, String status,
                              LocalDateTime lastMessageAt, LocalDateTime createdAt) {
    }

    public record MessageView(String id, String runId, Long seq, String role, String content,
                              String contentType, LocalDateTime createdAt) {
    }

    public record MessagePage(List<MessageView> items, long lastSeq, boolean hasMore) {
    }

    public record DeleteResult(String id, boolean softDeleted) {
    }

    /** 校验用：消息文本不允许为空（前端也应拦，但后端是最后一道）。 */
    public record SendMessageRequest(@NotBlank @Size(max = 8000) String text) {
    }
}
