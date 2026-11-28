package com.aida.permission.domain;

import java.util.Locale;

/**
 * 权限档位：把"要不要审批"从写死的流程变成配置（M5-P1）。
 *
 * <p>三档语义（Web 会话与 IM 通道**完全一致**，值也共用）：</p>
 *
 * <ul>
 *   <li>{@code STRICT}：CONFIRM 一律走审批（Web 弹窗 / IM 一次性口令），默认值；</li>
 *   <li>{@code TRUSTED}：CONFIRM 直接放行，但必须留审计（谁在什么档位下放过了什么）；</li>
 *   <li>{@code READONLY}：CONFIRM 直接拒绝，不弹窗、不生成审批单，原因回给模型。</li>
 * </ul>
 *
 * <p>为什么只作用于 CONFIRM：ALLOW 本来就是放行，DENY 是硬拒绝——
 * 任何档位都不能把 DENY 放宽（SPEC §8.1 判定顺序第 1 步不可覆盖）。
 * 换句话说，档位是"审批策略"，不是"权限开关"。</p>
 */
public enum PermissionMode {

    STRICT,
    TRUSTED,
    READONLY;

    /** 非法/空值一律退回 STRICT：安全策略出错时必须往严的方向退。 */
    public static PermissionMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return STRICT;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "TRUSTED" -> TRUSTED;
            case "READONLY" -> READONLY;
            default -> STRICT;
        };
    }

    /**
     * 按档位收敛一次判定结果。
     *
     * <p>只动 CONFIRM：ALLOW 与 DENY 原样返回。这样"档位"与"工具规则"是两个
     * 正交的维度，排障时能一眼看出某次调用是"被规则拒"还是"被档位拒"。</p>
     */
    public PermissionLevel apply(PermissionLevel level) {
        if (level != PermissionLevel.CONFIRM) {
            return level;
        }
        return switch (this) {
            case STRICT -> PermissionLevel.CONFIRM;
            case TRUSTED -> PermissionLevel.ALLOW;
            case READONLY -> PermissionLevel.DENY;
        };
    }

    /** 档位改动后写进判定原因，便于前端/日志说明"为什么没弹窗"。 */
    public String reasonSuffix() {
        return switch (this) {
            case STRICT -> "";
            case TRUSTED -> "（会话档位 TRUSTED：自动批准）";
            case READONLY -> "（会话档位 READONLY：拒绝改动类操作）";
        };
    }
}
