package com.aida.chat.api;

import com.aida.chat.api.dto.AttachmentDtos;
import com.aida.chat.service.AttachmentService;
import com.aida.chat.service.ConversationService;
import com.aida.chat.store.ChatAttachmentEntity;
import com.aida.chat.store.ChatMessageEntity;
import com.aida.chat.store.ChatSessionEntity;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 会话接口（SPEC §5.1）：列表 / 新建 / 历史消息 / 删除（软删）。
 */
@Tag(name = "会话")
@RestController
@RequestMapping("/api/v1/sessions")
public class SessionController {

    private final ConversationService conversationService;
    private final AttachmentService attachments;

    public SessionController(ConversationService conversationService, AttachmentService attachments) {
        this.conversationService = conversationService;
        this.attachments = attachments;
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
        // 附件一次查完：每条消息查一次 SQL 会让 200 条历史变成 200 次往返
        Map<String, List<ChatAttachmentEntity>> grouped = attachments.byMessageIds(
                rows.stream().map(ChatMessageEntity::getId).toList());
        List<MessageView> items = rows.stream()
                .map(row -> toView(row, grouped.getOrDefault(row.getId(), List.of())))
                .toList();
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

    /**
     * 设置会话的权限档位（M5-P1 验收 1/2）。
     *
     * <p>改完**下一条消息的第一次工具判定**就生效：判定链每次都回表读档位，
     * 不做缓存，所以不存在"改了要重启才生效"。缓存在这里不是优化，是隐患。</p>
     */
    @Operation(summary = "设置会话权限档位（STRICT / TRUSTED / READONLY）")
    @PutMapping("/{id}/permission")
    public Result<SessionView> setPermission(@PathVariable String id,
                                             @Valid @RequestBody PermissionModeRequest request,
                                             Authentication authentication) {
        String user = requireUser(authentication);
        return Result.ok(toView(conversationService.setPermissionMode(id, user, request.mode())));
    }

    private String requireUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return String.valueOf(authentication.getName());
    }

    private SessionView toView(ChatSessionEntity entity) {
        return new SessionView(entity.getId(), entity.getTitle(), entity.getEntry(),
                entity.getStatus(), entity.getLastMessageAt(), entity.getCreatedAt(),
                entity.getPermissionMode());
    }

    private MessageView toView(ChatMessageEntity entity, List<ChatAttachmentEntity> rows) {
        return new MessageView(entity.getId(), entity.getRunId(), entity.getSeq(), entity.getRole(),
                entity.getContent(), entity.getContentType(), entity.getCreatedAt(),
                rows.stream().map(AttachmentDtos.AttachmentView::of).toList());
    }

    public record CreateSessionRequest(@Size(max = 200) String title) {
    }

    public record SessionView(String id, String title, String entry, String status,
                              LocalDateTime lastMessageAt, LocalDateTime createdAt,
                              String permissionMode) {
    }

    /** mode 只收三档；非法值由 ConversationService 收敛成 STRICT，不报错（安全方向退让）。 */
    public record PermissionModeRequest(@NotBlank @Size(max = 16) String mode) {
    }

    public record MessageView(String id, String runId, Long seq, String role, String content,
                              String contentType, LocalDateTime createdAt,
                              List<AttachmentDtos.AttachmentView> attachments) {
    }

    public record MessagePage(List<MessageView> items, long lastSeq, boolean hasMore) {
    }

    public record DeleteResult(String id, boolean softDeleted) {
    }

    /**
     * 发送消息（M3.5）：{@code text} 可以为空，只要带了附件。
     *
     * <p>这里只挡"明显失控"的数组长度（防一条请求塞上千个 id）；
     * 真正的 4 个上限由 {@code AttachmentService} 判，这样超限能返回
     * 业务码 60021 与中文原因，而不是笼统的"参数校验失败"。</p>
     */
    public record SendMessageRequest(
            @Size(max = 8000) String text,
            @Size(max = 50) List<@Valid AttachmentInput> attachments,
            /** M5：本轮要预加载的技能 id（聊天栏里选中的）；不传=只用目录 */
            @Size(max = 10) List<@Size(max = 32) String> skills
    ) {
    }

    public record AttachmentInput(
            @NotBlank @Size(max = 32) String fileId,
            @Size(max = 16) String kind,
            @Size(max = 500) String caption
    ) {
    }
}
