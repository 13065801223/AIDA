package com.aida.channel.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** IM 远程入口白名单（V7 channel_account）。只认登记过的 wxid / QQ openid。 */
@Data
@TableName("channel_account")
public class ChannelAccountEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;

    /** WECHAT / QQ */
    private String channel;

    @TableField("external_id")
    private String externalId;

    @TableField("display_name")
    private String displayName;

    /** 审批 PIN 的 BCrypt 摘要；空表示未设置（此时 CONFIRM 一律拒绝） */
    @TableField("pin_hash")
    private String pinHash;

    /** 该通道的审批策略：STRICT（口令）/ TRUSTED（自动批准并审计）/ READONLY（拒绝 CONFIRM） */
    @TableField("permission_mode")
    private String permissionMode;

    private Boolean enabled;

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
