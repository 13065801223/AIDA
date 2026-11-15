package com.aida.permission.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 权限规则（SPEC §6.1 perm_rule）。软删走 del_status + del_by。
 */
@Data
@TableName("perm_rule")
public class PermRuleEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    /** 用户 / 角色 / * */
    private String subject;

    @TableField("tool_name")
    private String toolName;

    /** 正则或路径前缀 */
    private String pattern;

    private String level;

    @TableField("entry_scope")
    private String entryScope;

    private Integer priority;

    private Boolean enabled;

    /** BUILTIN / USER */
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
