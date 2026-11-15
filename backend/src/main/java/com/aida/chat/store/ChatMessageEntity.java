package com.aida.chat.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 消息（SPEC §6.1 chat_message）。seq 为会话内递增序号，历史按 seq 游标分页。
 */
@Data
@TableName("chat_message")
public class ChatMessageEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("session_id")
    private String sessionId;

    @TableField("run_id")
    private String runId;

    private Long seq;

    /** user / assistant / tool / system */
    private String role;

    private String content;

    @TableField("content_type")
    private String contentType;

    @TableField("token_in")
    private Integer tokenIn;

    @TableField("token_out")
    private Integer tokenOut;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableLogic
    @TableField("del_status")
    private Integer delStatus;

    @TableField("del_by")
    private String delBy;
}
