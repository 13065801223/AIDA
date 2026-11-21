package com.aida.model.api.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 模型配置视图。
 *
 * <p>{@code apiKeyMasked} 是唯一对外暴露的密钥形态（{@code sk-****abcd}）：
 * 明文与 {@code api_key_enc} 密文都不出现在响应里（SPEC §9.3）。</p>
 */
public record ModelView(
        String id,
        String name,
        String purpose,
        String baseUrl,
        String model,
        BigDecimal temperature,
        Integer maxTokens,
        boolean isDefault,
        boolean isFallback,
        boolean enabled,
        String apiKeyMasked,
        /** P-1 探测结论：SUPPORTED / VISION_ONLY / UNSUPPORTED；null = 没探测过。 */
        String visionState,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
