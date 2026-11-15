package com.aida.permission.domain;

/**
 * 工具权限三级（SPEC §8.1）。
 */
public enum PermissionLevel {

    /** 只读或瞬时可逆：直接执行。 */
    ALLOW,

    /** 有副作用：弹窗审批（TTL 120s），远程入口默认拒绝。 */
    CONFIRM,

    /** 高危：不可审批，硬拒。 */
    DENY;

    public static PermissionLevel parse(String raw, PermissionLevel fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return PermissionLevel.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }

    /** 取更严格的一个：规则合并、多规则命中时的唯一合并方式。 */
    public PermissionLevel worst(PermissionLevel other) {
        if (other == null) {
            return this;
        }
        return this.ordinal() >= other.ordinal() ? this : other;
    }
}
