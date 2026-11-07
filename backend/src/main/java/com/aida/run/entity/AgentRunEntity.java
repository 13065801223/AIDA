package com.aida.run.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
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
    private String traceId;
    /** 建行时间。DDL 里是 NOT NULL 且不依赖数据库默认值，双方言都必须由应用赋值。 */
    private LocalDateTime createdAt;
}
