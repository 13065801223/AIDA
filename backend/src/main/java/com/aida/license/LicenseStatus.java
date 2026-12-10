package com.aida.license;

import java.util.List;

/**
 * 授权状态（M5-P6）。
 *
 * @param enabled    License 模块是否启用（false 时一切能力放开，个人版行为）
 * @param licensed   当前是否有效授权
 * @param readOnly   是否处于只读降级（enabled && !licensed && enforced）
 * @param fingerprint 本机硬件指纹（用于向发行方申请授权码）
 * @param licensee   被授权方
 * @param expiresAt  到期时间（ISO-8601，空 = 永久）
 * @param features   功能位（预留：pro / team 等）
 * @param reason     状态原因：OK / DISABLED / NO_LICENSE / EXPIRED / FINGERPRINT_MISMATCH / INVALID
 */
public record LicenseStatus(boolean enabled, boolean licensed, boolean readOnly, String fingerprint,
                            String licensee, String expiresAt, List<String> features, String reason) {
}
