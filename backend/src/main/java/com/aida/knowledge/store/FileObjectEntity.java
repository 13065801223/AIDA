package com.aida.knowledge.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一次上传的文件（V5 新增）。
 *
 * <p>{@code object_key} 一定由后端生成：{@code {userId}/{yyyyMM}/{ulid}}。
 * 允许前端指定 key 就等于允许它覆盖别人的对象——这类漏洞通常写在"先跑通再说"的代码里。</p>
 *
 * <p>{@code upload_id} 是对象存储的分片句柄；desktop 走本地盘时留空，
 * 续传点靠 {@code <data_dir>/upload/{fileId}/part-N} 文件是否存在判断。</p>
 */
@Data
@TableName("file_object")
public class FileObjectEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("user_id")
    private String userId;

    @TableField("object_key")
    private String objectKey;

    private String name;

    @TableField("size_bytes")
    private Long sizeBytes;

    private String mime;

    private String sha256;

    /** MINIO / LOCAL */
    private String storage;

    @TableField("upload_id")
    private String uploadId;

    @TableField("part_size")
    private Integer partSize;

    @TableField("total_parts")
    private Integer totalParts;

    /**
     * KB / CHAT（V6 新增）。
     *
     * <p>同一套分片上传服务两种用途：知识库进解析流水线，聊天附件只挂消息。
     * 用途落库而不是靠"第二次请求里说的"，是为了让"要不要解析"只有一个判定来源。</p>
     */
    private String purpose;

    /** UPLOADING / COMPLETE / ABORTED */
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
