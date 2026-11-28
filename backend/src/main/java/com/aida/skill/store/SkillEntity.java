package com.aida.skill.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 技能（账号级）：{@code skills/<name>/SKILL.md} 的库化版本。
 *
 * <p>正文存库（可编辑、可版本化、可跨机器），落盘由 agent 按需完成——
 * 因为技能里的脚本要靠 {@code bash} 真执行，只在库里存正文不够用。</p>
 */
@Data
@TableName("skill")
public class SkillEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("user_id")
    private String userId;

    private String name;

    private String description;

    /** SKILL.md 正文（已去掉 frontmatter）。 */
    private String content;

    /** 同目录脚本等文件：[{"path":"a.py","content":"..."}]。 */
    @TableField("files_json")
    private String filesJson;

    private Boolean enabled;

    /** 每次编辑 +1；agent 侧据此判断要不要重写落盘文件。 */
    private Integer version;

    /** UPLOAD / SEED */
    private String source;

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
