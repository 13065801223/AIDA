package com.aida.channel.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * IM 消息（V7 channel_message）。三件事合一张表：
 * 入站去重（external_msg_id）、幂等（client_msg_id）、离线队列（status + PENDING）。
 */
@Data
@TableName("channel_message")
public class ChannelMessageEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;

    /** WECHAT / QQ */
    private String channel;

    /** 机器人账号（多账号隔离） */
    @TableField("account_id")
    private String accountId;

    /** 会话方：wxid / QQ openid */
    @TableField("peer_id")
    private String peerId;

    /** IN / OUT */
    private String direction;

    @TableField("external_msg_id")
    private String externalMsgId;

    @TableField("client_msg_id")
    private String clientMsgId;

    @TableField("session_id")
    private String sessionId;

    @TableField("run_id")
    private String runId;

    private String content;

    /** PENDING / PROCESSING / DONE / FAILED / DROPPED */
    private String status;

    @TableField("error_code")
    private Integer errorCode;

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
