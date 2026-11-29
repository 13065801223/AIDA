package com.aida.chat.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话（SPEC §6.1 chat_session）。软删：删会话 = 会话 + 其下消息两条 UPDATE（同事务）。
 */
@Data
@TableName("chat_session")
public class ChatSessionEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("user_id")
    private String userId;

    private String title;

    /** WEB / SCHEDULE / WECHAT / API */
    private String entry;

    private String status;

    @TableField("last_message_at")
    private LocalDateTime lastMessageAt;

    /** 归档与删除是两个独立维度（ADR-0002），不要合并。 */
    private Boolean archived;

    /** STRICT / TRUSTED / READONLY（M5-P1）：只影响 CONFIRM 级工具，见 PermissionMode。 */
    @TableField("permission_mode")
    private String permissionMode;

    /** 任务卡 JSON（M5-P3）：{"goal": "...", "constraints": ["..."]}，压缩时不可丢。 */
    @TableField("task_card")
    private String taskCard;

    @TableField("task_card_at")
    private LocalDateTime taskCardAt;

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
