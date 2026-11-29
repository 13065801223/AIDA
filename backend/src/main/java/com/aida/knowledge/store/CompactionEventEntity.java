package com.aida.knowledge.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一次上下文压缩的证据（V11）。
 *
 * <p>为什么独立成表而不是只写 run_event：run_event 按 30 天物理清理，
 * 而"这轮为什么把我的历史砍了"是长期排障问题；另外这里要按 token 数、
 * 丢弃条数做聚合，塞在事件 payload 里没法查。</p>
 */
@Data
@TableName("compaction_event")
public class CompactionEventEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("user_id")
    private String userId;

    @TableField("session_id")
    private String sessionId;

    @TableField("run_id")
    private String runId;

    /** 1–3：落盘 / snip / 微压缩（不产生模型调用）；4：模型总结。 */
    private Integer layer;

    /** TOKEN_RATIO / STEP_LIMIT / MESSAGE_COUNT / CALL_BUDGET */
    @TableField("trigger_reason")
    private String triggerReason;

    @TableField("before_messages")
    private Integer beforeMessages;

    @TableField("after_messages")
    private Integer afterMessages;

    @TableField("dropped_messages")
    private Integer droppedMessages;

    @TableField("tokens_before")
    private Integer tokensBefore;

    @TableField("tokens_after")
    private Integer tokensAfter;

    @TableField("window_tokens")
    private Integer windowTokens;

    @TableField("transcript_path")
    private String transcriptPath;

    /** JSON 数组：[{role, preview}]，最多 20 条，只存摘要不存正文。 */
    @TableField("dropped_json")
    private String droppedJson;

    /** 压缩当时的任务卡快照（JSON），用来证明"约束没有被压掉"。 */
    @TableField("task_card")
    private String taskCard;

    @TableField("created_at")
    private LocalDateTime createdAt;
}
