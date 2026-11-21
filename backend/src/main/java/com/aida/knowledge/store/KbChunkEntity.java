package com.aida.knowledge.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一个切片（V5 新增）。
 *
 * <p>正文以本表为准：向量库是派生数据，丢了可以按这里重算（SPEC §9.1）。
 * {@code id} 同时作为 Qdrant 的 point id，删文档时两边用同一个号对账。</p>
 */
@Data
@TableName("kb_chunk")
public class KbChunkEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("doc_id")
    private String docId;

    @TableField("user_id")
    private String userId;

    private Integer seq;

    private String content;

    private Integer tokens;

    /** 所在标题 / 符号名（代码切片用于定位） */
    private String heading;

    @TableField("vector_id")
    private String vectorId;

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
