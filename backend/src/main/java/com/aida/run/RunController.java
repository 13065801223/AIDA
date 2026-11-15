package com.aida.run;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * run 管理接口。
 *
 * <p>M0 只提供"删除一次 run 记录"，用于验证软删链路；M1 的会话消息删除复用
 * 同一套 {@link SoftDeleteService}，不重复实现。</p>
 */
@Tag(name = "Run 管理")
@RestController
@RequestMapping("/api/v1/runs")
public class RunController {

    private final SoftDeleteService softDeleteService;

    public RunController(SoftDeleteService softDeleteService) {
        this.softDeleteService = softDeleteService;
    }

    /**
     * 软删除一次 run：物理行保留，del_status=1、del_by=操作人。
     *
     * <p>刻意不删对应的 run_event —— 事件流是排障证据，按 30 天保留期统一清理。</p>
     */
    @Operation(summary = "软删除一次 run（物理行保留）")
    @DeleteMapping("/{runId}")
    public Result<RunDeleteResponse> delete(@PathVariable String runId, Authentication authentication) {
        String operator = authentication == null ? null : authentication.getName();
        int affected = softDeleteService.markDeleted(SoftDeleteTable.AGENT_RUN, runId, operator);
        if (affected == 0) {
            throw new BizException(ErrorCode.RUN_NOT_FOUND);
        }
        return Result.ok(new RunDeleteResponse(runId, true, affected));
    }

    public record RunDeleteResponse(String runId, boolean softDeleted, int affectedRows) {
    }
}
