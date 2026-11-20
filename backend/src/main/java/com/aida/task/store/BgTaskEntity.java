package com.aida.task.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 后台命令（V4 新增）。
 *
 * <p>id 直接用 agent 侧的 bgTaskId：模型、前端、日志里是同一个号，
 * 排查"这条命令到底跑完没"时不需要做二次映射。</p>
 *
 * <p>只存状态与输出尾部，不存完整日志：完整输出在 agent 的
 * {@code <data_dir>/bg/*.log} 里，数据库不该承担日志仓库的角色。</p>
 */
@Data
@TableName("bg_task")
public class BgTaskEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String runId;

    private String sessionId;

    private String userId;

    private String command;

    /** RUNNING / COMPLETED / FAILED / KILLED / INTERRUPTED */
    private String status;

    @TableField("exit_code")
    private Integer exitCode;

    /** 最后一次已知输出的尾部 */
    private String preview;

    @TableField("log_path")
    private String logPath;

    @TableField("started_at")
    private LocalDateTime startedAt;

    @TableField("ended_at")
    private LocalDateTime endedAt;

    @TableField("heartbeat_at")
    private LocalDateTime heartbeatAt;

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
