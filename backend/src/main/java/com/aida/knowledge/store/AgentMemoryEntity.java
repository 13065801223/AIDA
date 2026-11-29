package com.aida.knowledge.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 长期记忆的元数据（V5 新增）。向量在 Qdrant（aida_memory_{dim}），正文在这里。
 *
 * <p>为什么两处都存：向量库负责"找出相似的三条"，数据库负责"哪条被用过几次、
 * 什么时候该淘汰"。只用向量库的话，淘汰策略就只能靠 payload 里塞计数器，
 * 而这类计数恰恰是最需要 SQL 排障的东西。</p>
 */
@Data
@TableName("agent_memory")
public class AgentMemoryEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("user_id")
    private String userId;

    /** FACT / PREFERENCE / EVENT */
    private String kind;

    private String content;

    @TableField("source_session_id")
    private String sourceSessionId;

    @TableField("source_run_id")
    private String sourceRunId;

    @TableField("vector_id")
    private String vectorId;

    private Integer hits;

    @TableField("last_hit_at")
    private LocalDateTime lastHitAt;

    /** M5-P3：固定后不参与淘汰（淘汰在 agent 侧跑，这里由 agent 反查）。 */
    private Boolean pinned;

    @TableField("pinned_at")
    private LocalDateTime pinnedAt;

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
