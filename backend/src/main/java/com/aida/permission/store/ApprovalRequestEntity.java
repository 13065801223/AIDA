package com.aida.permission.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 审批单（SPEC §6.1 approval_request / §8.2 安全属性）。
 *
 * <p>一次性：status 一旦离开 PENDING 就不能再用（靠条件更新保证，见 ApprovalService）。
 * 证据表，不做软删。</p>
 */
@Data
@TableName("approval_request")
public class ApprovalRequestEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("run_id")
    private String runId;

    @TableField("tool_call_id")
    private String toolCallId;

    private String level;

    private String reason;

    /** agent 侧计算的入参摘要，Java 只做透传与比对（不重算，避免跨语言规范化差异）。 */
    @TableField("input_digest")
    private String inputDigest;

    /** PENDING / APPROVED / DENIED / EXPIRED */
    private String status;

    @TableField("expires_at")
    private LocalDateTime expiresAt;

    @TableField("decided_by")
    private String decidedBy;

    @TableField("decided_at")
    private LocalDateTime decidedAt;

    private String comment;

    /** WEB / SCHEDULE / WECHAT / API（V3 新增）。 */
    private String entry;

    @TableField("created_at")
    private LocalDateTime createdAt;
}
