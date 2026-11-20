package com.aida.taskbus.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * TaskBus 持久化队列（SPEC §6.1 scheduled_task 之外的工程表，V4 新增）。
 *
 * <p>status 只有四个值：PENDING / PROCESSING / DONE / DEAD。
 * 没有 DELETED——队列行只增不删，死信保留下来供排障与人工重放。</p>
 */
@Data
@TableName("task_message")
public class TaskMessageEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String topic;

    /** 可空；非空时同 topic 内去重 */
    private String dedupKey;

    /** JSON 文本，业务结构由处理器决定 */
    private String payload;

    /** PENDING / PROCESSING / DONE / DEAD */
    private String status;

    private Integer attempts;

    @TableField("next_attempt_at")
    private LocalDateTime nextAttemptAt;

    @TableField("last_error")
    private String lastError;

    @TableLogic
    @TableField("del_status")
    private Integer delStatus;

    @TableField("del_by")
    private String delBy;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
