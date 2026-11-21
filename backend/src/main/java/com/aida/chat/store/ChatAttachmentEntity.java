package com.aida.chat.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 聊天附件（V6 新增）。
 *
 * <p>只存"这条消息挂了哪个文件"，不存字节：文件仍在 {@code file_object} 指向的
 * 对象里，取内容走内部流式接口（SPEC §12.1 的"字节不经过 Java 堆"）。</p>
 *
 * <p>{@code status} 两态：DRAFT（上传完成、会话还没发出去）与 BOUND（已属于某条消息）。
 * DRAFT 行的 {@code message_id} 为空——不用"空字符串"占位，那会让
 * {@code where message_id = ?} 意外命中。</p>
 */
@Data
@TableName("chat_attachment")
public class ChatAttachmentEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("message_id")
    private String messageId;

    @TableField("file_id")
    private String fileId;

    /** image / pdf / docx / xlsx */
    private String kind;

    private String name;

    private String mime;

    @TableField("size_bytes")
    private Long sizeBytes;

    private Integer width;

    private Integer height;

    @TableField("page_count")
    private Integer pageCount;

    private String caption;

    @TableField("sort_no")
    private Integer sortNo;

    /** DRAFT / BOUND */
    private String status;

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
