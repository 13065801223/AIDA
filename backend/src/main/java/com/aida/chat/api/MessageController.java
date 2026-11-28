package com.aida.chat.api;

import com.aida.chat.service.AttachmentService;
import com.aida.chat.service.ConversationService;
import com.aida.common.Result;
import com.aida.common.TraceIdHolder;
import com.aida.run.service.RunService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 发送消息 → 触发一次 run（SPEC §5.1）。
 *
 * <p>返回 {@code runId} 后，前端立刻去订阅 {@code /runs/{runId}/events}。
 * 两步分开是刻意的：POST 可能因为并发/未配置模型而失败，这时还没有流要挂。</p>
 */
@Tag(name = "聊天")
@RestController
@RequestMapping("/api/v1/sessions")
public class MessageController {

    private final RunService runService;
    private final ConversationService conversations;

    public MessageController(RunService runService, ConversationService conversations) {
        this.runService = runService;
        this.conversations = conversations;
    }

    @Operation(summary = "发送消息，创建 run（可带附件）")
    @PostMapping("/{id}/messages")
    public Result<SendResult> send(@PathVariable String id,
                                   @Valid @RequestBody SessionController.SendMessageRequest request,
                                   Authentication authentication) {
        String user = authentication == null ? null : String.valueOf(authentication.getName());
        conversations.requireSession(id, user);
        List<AttachmentService.Input> inputs = request.attachments() == null ? List.of()
                : request.attachments().stream()
                .map(item -> new AttachmentService.Input(item.fileId(), item.kind(), item.caption()))
                .toList();
        RunService.StartResult started = runService.start(id, request.text(), inputs,
                request.skills() == null ? List.of() : request.skills(), user, TraceIdHolder.current());
        return Result.ok(new SendResult(started.runId(), started.userMessageId(), started.userMessageSeq()));
    }

    public record SendResult(String runId, String userMessageId, long userMessageSeq) {
    }
}
