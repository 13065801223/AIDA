package com.aida.schedule.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 定时任务（SPEC §6.1 scheduled_task）。
 *
 * <p>{@code next_run_at} 由应用侧算好落库：扫描只做时间比较，不在 SQL 里算 cron
 * （MySQL/SQLite 都没有这个能力，硬算就是方言分叉）。</p>
 */
@Data
@TableName("scheduled_task")
public class ScheduledTaskEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;

    /** 结果落到哪个会话；为空时由 dispatch 建一个 */
    private String sessionId;

    private String name;

    /** 5 段式：分 时 日 月 周 */
    private String cron;

    /** 到点后发给 agent 的那句话 */
    private String prompt;

    /** WEB / SCHEDULE / WECHAT / API */
    private String entry;

    private Boolean enabled;

    @TableField("next_run_at")
    private LocalDateTime nextRunAt;

    @TableField("last_run_at")
    private LocalDateTime lastRunAt;

    @TableField("last_run_id")
    private String lastRunId;

    @TableField("last_status")
    private String lastStatus;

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
