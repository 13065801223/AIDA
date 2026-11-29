package com.aida.rbac.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 角色 → 权限点（V11）。参考数据，随迁移维护，不做软删。 */
@Data
@TableName("sys_role_permission")
public class SysRolePermissionEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String role;

    @TableField("permission_code")
    private String permissionCode;

    @TableField("created_at")
    private LocalDateTime createdAt;
}
