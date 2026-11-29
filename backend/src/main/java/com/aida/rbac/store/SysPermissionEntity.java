package com.aida.rbac.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 权限点字典（V11）。界面「角色矩阵」与权限校验共用一份 code。 */
@Data
@TableName("sys_permission")
public class SysPermissionEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String code;

    private String name;

    private String module;

    @TableField("created_at")
    private LocalDateTime createdAt;
}
