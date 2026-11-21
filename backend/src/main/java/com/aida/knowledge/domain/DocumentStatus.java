package com.aida.knowledge.domain;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;

import java.util.Map;
import java.util.Set;

/**
 * 文档流水线状态机（SPEC §12.2）。
 *
 * <pre>
 * PENDING ──▶ PARSING ──▶ EMBEDDING ──▶ READY
 *    │           │            │
 *    └───────────┴────────────┴──▶ FAILED ──(重试)──▶ PARSING
 * </pre>
 *
 * <p>为什么需要显式校验：TaskBus 会重试，两条重试路径可能一头一尾互相覆盖，
 * 出现"READY 被改回 PARSING"这种让前端进度条倒退的状态。这里只允许前向迁移
 * 与"失败重来"，其余一律拒绝并记日志。</p>
 */
public final class DocumentStatus {

    public static final String PENDING = "PENDING";
    public static final String PARSING = "PARSING";
    public static final String EMBEDDING = "EMBEDDING";
    public static final String READY = "READY";
    public static final String FAILED = "FAILED";

    public static final Set<String> ALL = Set.of(PENDING, PARSING, EMBEDDING, READY, FAILED);

    private static final Map<String, Set<String>> ALLOWED = Map.of(
            PENDING, Set.of(PARSING, FAILED),
            PARSING, Set.of(EMBEDDING, FAILED),
            EMBEDDING, Set.of(READY, FAILED),
            READY, Set.of(),
            // 失败后可重跑：解析阶段重来一次（embedding 也重新做，不搞半恢复）
            FAILED, Set.of(PARSING)
    );

    private DocumentStatus() {
    }

    public static boolean canMove(String from, String to) {
        if (from == null) {
            return true;
        }
        return ALLOWED.getOrDefault(from, Set.of()).contains(to);
    }

    public static void requireMove(String from, String to) {
        if (!canMove(from, to)) {
            throw new BizException(ErrorCode.KB_STATUS_INVALID,
                    "文档状态不允许从 " + from + " 变更为 " + to);
        }
    }

    public static boolean isTerminal(String status) {
        return READY.equals(status);
    }
}
