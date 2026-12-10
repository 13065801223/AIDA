package com.aida.auth.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 本机免登录凭据（V12）。
 *
 * <p>只存 token 的 SHA-256；明文写在 {@code {data-dir}/desktop/device.token}，
 * 由桌面壳与后端共用。{@code fingerprint} 是签发时的硬件指纹，拷到别的机器即失效。</p>
 */
@Data
@TableName("auth_device")
public class AuthDeviceEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("user_id")
    private String userId;

    @TableField("token_hash")
    private String tokenHash;

    private String fingerprint;

    @TableField("expires_at")
    private LocalDateTime expiresAt;

    @TableField("last_used_at")
    private LocalDateTime lastUsedAt;

    /** 退出登录/改密后置 1；与 sys_refresh_token 的语义保持一致。 */
    private Boolean revoked;

    private String ua;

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
