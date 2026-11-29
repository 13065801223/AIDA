package com.aida.auth.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 账号（V1 建表，M5-P3 起真正启用）。
 *
 * <p>M0–M5-2 期登录校验的是配置里的单用户（{@code aida.auth.single-user}），
 * 这张表一直空着；多用户阶段它以 {@code id} 作为**唯一身份**，业务表的
 * {@code user_id} 一律指向这里，而不是用户名——用户名可以改，身份不能。</p>
 */
@Data
@TableName("sys_user")
public class SysUserEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String username;

    @TableField("password_hash")
    private String passwordHash;

    @TableField("display_name")
    private String displayName;

    /** ADMIN / USER */
    private String role;

    /** ACTIVE / DISABLED */
    private String status;

    @TableField("last_login_at")
    private LocalDateTime lastLoginAt;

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
