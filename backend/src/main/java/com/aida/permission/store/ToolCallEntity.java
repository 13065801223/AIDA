package com.aida.permission.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 工具调用证据（SPEC §6.1 tool_call）。
 *
 * <p>证据类表**不做软删**（ADR-0002 明确不在软删范围）：它记录"谁在什么时候
 * 批了什么、执行结果如何"，删掉就等于销毁审计线索。</p>
 */
@Data
@TableName("tool_call")
public class ToolCallEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("run_id")
    private String runId;

    /** agent 侧工具调用 ID，全局唯一（唯一索引兜底幂等）。 */
    @TableField("tool_call_id")
    private String toolCallId;

    @TableField("tool_name")
    private String toolName;

    /** 入参 JSON 文本。 */
    private String input;

    /** 完整输出（LONGTEXT），模型只拿到截断后的 preview。 */
    private String output;

    private String level;

    /** 最终决策：APPROVED / DENIED / AUTO_ALLOW / AUTO_DENY */
    private String decision;

    @TableField("decision_by")
    private String decisionBy;

    /** PENDING / RUNNING / OK / FAILED / DENIED / CANCELLED */
    private String status;

    @TableField("duration_ms")
    private Long durationMs;

    private String error;

    @TableField("created_at")
    private LocalDateTime createdAt;
}
