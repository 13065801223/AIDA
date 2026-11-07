package com.aida.run.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * run_event：SSE 事件落库，按 (run_id, seq) 唯一，支持 lastEventId 续传。
 */
@Data
@TableName("run_event")
public class RunEventEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String runId;
    private Long seq;
    private String type;
    /** JSON 文本，跨库统一用 String 存（禁方言 JSON 类型）。 */
    private String payload;
    private LocalDateTime createdAt;
}
