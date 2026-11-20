package com.aida.task.api;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.task.service.BgTaskService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 后台任务接口（M2 §3）：列表 + 按需拉取输出。
 *
 * <p>输出刻意做成"显式拉取"而不是推到前端：后台命令的输出量不可控
 * （npm install 能刷几千行），推流会把 SSE 通道和后端内存一起拖垮。</p>
 */
@Tag(name = "后台任务")
@RestController
@RequestMapping("/api/v1/bg-tasks")
public class BgTaskController {

    private final BgTaskService bgTaskService;

    public BgTaskController(BgTaskService bgTaskService) {
        this.bgTaskService = bgTaskService;
    }

    @Operation(summary = "后台任务列表（可按 runId 过滤）")
    @GetMapping
    public Result<List<Map<String, Object>>> list(@RequestParam(required = false) String runId,
                                                  @RequestParam(defaultValue = "50") int limit,
                                                  Authentication authentication) {
        requireUser(authentication);
        return Result.ok(bgTaskService.list(runId, limit));
    }

    @Operation(summary = "拉取后台任务输出")
    @GetMapping("/{id}/output")
    public Result<Map<String, Object>> output(@PathVariable String id,
                                              @RequestParam(defaultValue = "0") int maxChars,
                                              @RequestParam(defaultValue = "0") int offset,
                                              Authentication authentication) {
        requireUser(authentication);
        return Result.ok(bgTaskService.output(id, maxChars, offset));
    }

    private void requireUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
    }
}
