package com.aida.model.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 模型供应商（SPEC §6.1 model_provider）。
 *
 * <p>api_key 只存 AES-256-GCM 密文，任何响应里都不出现该字段（见 ModelProviderService 的
 * 脱敏视图）。软删走 del_status + del_by（ADR-0002）。</p>
 */
@Data
@TableName("model_provider")
public class ModelProviderEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String name;

    /** chat / utility / embedding */
    private String purpose;

    @TableField("base_url")
    private String baseUrl;

    /** AES-256-GCM 密文，Base64(iv||ciphertext||tag)。 */
    @TableField("api_key_enc")
    private String apiKeyEnc;

    private String model;

    private BigDecimal temperature;

    @TableField("max_tokens")
    private Integer maxTokens;

    @TableField("is_default")
    private Boolean defaultProvider;

    @TableField("is_fallback")
    private Boolean fallbackProvider;

    private Boolean enabled;

    /** JSON 文本（预留，业务层序列化）。 */
    private String extra;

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
