package com.aida.model.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/**
 * 模型配置写入请求。
 *
 * <p>{@code apiKey} 为 null 或空表示"不改动已存的密钥"（更新场景）；
 * 新建时必须提供（本地模型可填空串，仍会走加密流程存哨兵）。</p>
 */
public record ModelRequest(
        @NotBlank @Size(max = 64) String name,
        String purpose,
        @NotBlank @Size(max = 255) String baseUrl,
        @NotBlank @Size(max = 128) String model,
        @Size(max = 512) String apiKey,
        BigDecimal temperature,
        Integer maxTokens,
        Boolean isDefault,
        Boolean isFallback,
        Boolean enabled
) {
}
