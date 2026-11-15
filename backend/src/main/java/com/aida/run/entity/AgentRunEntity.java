package com.aida.run.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * agent_run：一次 run 的生命周期。主键是应用层生成的 ULID 字符串（禁自增）。
 */
@Data
@TableName("agent_run")
public class AgentRunEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String sessionId;
    private String userId;
    private String entry;
    private String status;
    private String model;
    private Integer steps;
    private Integer promptTokens;
    private Integer completionTokens;
    private BigDecimal cost;
    private String errorCode;
    private String errorMsg;
    private LocalDateTime startedAt;
    private LocalDateTime endedAt;
    /** 最近心跳：后端重启时据此识别"僵死的 RUNNING"（V3 新增列）。 */
    private LocalDateTime heartbeatAt;
    private String traceId;
    /** 建行时间。DDL 里是 NOT NULL 且不依赖数据库默认值，双方言都必须由应用赋值。 */
    private LocalDateTime createdAt;

    /**
     * 逻辑删除标记：0=正常 1=已删除。带上它，MyBatis-Plus 会在所有查询里自动追加
     * {@code del_status = 0}，{@code selectById} 查不到已删行。
     */
    @TableLogic
    private Integer delStatus;

    /**
     * 删除人 user_id（系统触发写 SYSTEM）。
     *
     * <p>注意：MyBatis-Plus 的 {@code removeById} 只会写 del_status，不会写这一列，
     * 因此业务代码禁止直接调用 removeById，统一走 {@code SoftDeleteService}。</p>
     */
    private String delBy;
}
