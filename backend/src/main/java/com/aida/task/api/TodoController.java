package com.aida.task.api;

import com.aida.chat.service.ConversationService;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.task.service.TodoService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 任务清单查询（M2 §1）。写入只走 agent 事件，不开放手工改——
 * 清单是"模型正在怎么做"的投影，人工篡改会让模型与界面各说一套。
 */
@Tag(name = "任务清单")
@RestController
@RequestMapping("/api/v1/sessions/{sessionId}/todos")
public class TodoController {

    private final TodoService todoService;
    private final ConversationService conversations;

    public TodoController(TodoService todoService, ConversationService conversations) {
        this.todoService = todoService;
        this.conversations = conversations;
    }

    @Operation(summary = "会话当前任务清单")
    @GetMapping
    public Result<List<Map<String, Object>>> list(@PathVariable String sessionId,
                                                  Authentication authentication) {
        String user = requireUser(authentication);
        conversations.requireSession(sessionId, user);
        return Result.ok(todoService.list(sessionId).stream().map(todoService::view).toList());
    }

    private String requireUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return String.valueOf(authentication.getName());
    }
}
