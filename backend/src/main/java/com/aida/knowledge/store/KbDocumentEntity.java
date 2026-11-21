package com.aida.knowledge.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 知识库文档（V5 新增）。
 *
 * <p>状态机只有五态：PENDING → PARSING → EMBEDDING → READY / FAILED。
 * 迁移由 {@code DocumentStatus} 校验，非法跳转直接抛错——
 * 否则会出现"EMBEDDING 直接跳回 PENDING"这类把用户搞糊涂的状态。</p>
 */
@Data
@TableName("kb_document")
public class KbDocumentEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("user_id")
    private String userId;

    @TableField("file_id")
    private String fileId;

    private String name;

    private String mime;

    @TableField("size_bytes")
    private Long sizeBytes;

    /** UPLOAD / TEXT */
    private String source;

    /** PENDING / PARSING / EMBEDDING / READY / FAILED */
    private String status;

    private String error;

    @TableField("chunk_count")
    private Integer chunkCount;

    @TableField("token_count")
    private Integer tokenCount;

    /** aida_kb_{model}_{dim} */
    private String collection;

    @TableField("vector_model")
    private String vectorModel;

    private Integer dim;

    /** JSON 数组文本（双方言红线：JSON 一律存 TEXT） */
    private String tags;

    @TableField("started_at")
    private LocalDateTime startedAt;

    @TableField("finished_at")
    private LocalDateTime finishedAt;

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
