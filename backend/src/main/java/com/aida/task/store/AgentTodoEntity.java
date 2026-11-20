package com.aida.task.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话内任务清单的一行（V4 新增）。
 *
 * <p>由模型 {@code todo_write} 的输出落库：模型每次提交**完整清单**，服务端按
 * (session_id, item_id) 做"有则更新、无则插入、清单里没有的软删"。这样前端刷新
 * 页面、甚至换一台机器登录，都能看到同一份进度。</p>
 */
@Data
@TableName("agent_todo")
public class AgentTodoEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String sessionId;

    /** 最近一次提交它的 run */
    private String runId;

    /** 模型给的标识，只在会话内唯一 */
    private String itemId;

    private String title;

    /** PENDING / IN_PROGRESS / DONE / CANCELLED */
    private String status;

    private String note;

    /** 清单内顺序 */
    private Integer seq;

    @TableLogic
    @TableField("del_status")
    private Integer delStatus;

    @TableField("del_by")
    private String delBy;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
