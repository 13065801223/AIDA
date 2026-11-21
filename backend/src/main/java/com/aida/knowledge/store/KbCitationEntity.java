package com.aida.knowledge.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一次 run 的检索引用快照（V5 新增）。
 *
 * <p>存的是**检索当时**的片段与分数：文档后来被改/删，都不影响这条历史回答
 * "当时依据的是哪几段"。这正是"给出处"和"给个链接"的区别。</p>
 */
@Data
@TableName("kb_citation")
public class KbCitationEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("run_id")
    private String runId;

    @TableField("session_id")
    private String sessionId;

    @TableField("user_id")
    private String userId;

    @TableField("doc_id")
    private String docId;

    @TableField("doc_name")
    private String docName;

    @TableField("chunk_id")
    private String chunkId;

    private Integer seq;

    private Double score;

    private String quote;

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
