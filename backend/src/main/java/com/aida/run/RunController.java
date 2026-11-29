package com.aida.run;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.rbac.PermissionCode;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.run.service.RunService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.Authentication;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * run 管理接口。
 *
 * <p>M0 只提供"删除一次 run 记录"，用于验证软删链路；M1 增加取消。
 * 会话消息删除复用同一套 {@link SoftDeleteService}，不重复实现。</p>
 */
@Tag(name = "Run 管理")
@RestController
@RequestMapping("/api/v1/runs")
@PreAuthorize("hasAuthority('" + PermissionCode.RUN_READ + "')")
public class RunController {

    private final SoftDeleteService softDeleteService;
    private final RunService runService;

    public RunController(SoftDeleteService softDeleteService, RunService runService) {
        this.softDeleteService = softDeleteService;
        this.runService = runService;
    }

    @Operation(summary = "run 快照（状态 + 事件游标）")
    @GetMapping("/{runId}")
    public Result<RunService.RunSnapshot> snapshot(@PathVariable String runId, Authentication authentication) {
        runService.requireOwner(runId, user(authentication));
        return Result.ok(runService.snapshot(runId));
    }

    @Operation(summary = "取消 run")
    @PostMapping("/{runId}/cancel")
    public Result<RunCancelResponse> cancel(@PathVariable String runId, Authentication authentication) {
        runService.requireOwner(runId, user(authentication));
        boolean cancelled = runService.cancel(runId);
        return Result.ok(new RunCancelResponse(runId, cancelled));
    }

    /**
     * 重跑被中断的 run（M2 验收 5）。
     *
     * <p>新建一个 run 而不是复用旧 runId：run 是"一次执行"的记录，允许被复写就
     * 破坏了事件流与审计的可追溯性。旧 run 保持 INTERRUPTED，新 run 从头记录。</p>
     */
    @Operation(summary = "重跑一次 run（重跑同一句输入，不是恢复中间态）")
    @PostMapping("/{runId}/retry")
    public Result<RunService.StartResult> retry(@PathVariable String runId, Authentication authentication) {
        String user = user(authentication);
        runService.requireOwner(runId, user);
        return Result.ok(runService.retry(runId, user, com.aida.common.TraceIdHolder.current()));
    }

    /**
     * 软删除一次 run：物理行保留，del_status=1、del_by=操作人。
     *
     * <p>刻意不删对应的 run_event —— 事件流是排障证据，按 30 天保留期统一清理。</p>
     */
    @Operation(summary = "软删除一次 run（物理行保留）")
    @DeleteMapping("/{runId}")
    public Result<RunDeleteResponse> delete(@PathVariable String runId, Authentication authentication) {
        String operator = user(authentication);
        runService.requireOwner(runId, operator);
        int affected = softDeleteService.markDeleted(SoftDeleteTable.AGENT_RUN, runId, operator);
        if (affected == 0) {
            throw new BizException(ErrorCode.RUN_NOT_FOUND);
        }
        return Result.ok(new RunDeleteResponse(runId, true, affected));
    }

    private static String user(Authentication authentication) {
        return authentication == null ? null : String.valueOf(authentication.getName());
    }

    public record RunDeleteResponse(String runId, boolean softDeleted, int affectedRows) {
    }

    public record RunCancelResponse(String runId, boolean cancelled) {
    }
}
