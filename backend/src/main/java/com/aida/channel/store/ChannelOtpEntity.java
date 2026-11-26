package com.aida.channel.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 远程审批的一次性口令 challenge（V7 channel_otp）。
 *
 * <p>只存 challenge 状态，不存 PIN 明文：PIN 的摘要挂在 {@code channel_account.pin_hash}，
 * 每次审批生成一条 challenge，验证通过即 USED，超时 EXPIRED，错 3 次 LOCKED。</p>
 */
@Data
@TableName("channel_otp")
public class ChannelOtpEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;

    private String channel;

    @TableField("peer_id")
    private String peerId;

    @TableField("approval_id")
    private String approvalId;

    @TableField("run_id")
    private String runId;

    /** PENDING / USED / LOCKED / EXPIRED */
    private String status;

    private Integer attempts;

    @TableField("expires_at")
    private LocalDateTime expiresAt;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;

    @TableLogic
    @TableField("del_status")
    private Integer delStatus;

    @TableField("del_by")
    private String delBy;
}
