package com.aida.common;

/**
 * 资源归属校验（M5-P3）。
 *
 * <p>为什么单独抽一个类：跨用户访问的判定会散落在会话、文档、切片、记忆、定时任务、
 * run 六七个 feature 里，各写一遍迟早出现"某处返回 404、某处返回 200"。
 * 这里把语义固定成两条，其余地方只调它：</p>
 * <ul>
 *   <li>资源不存在 → 调用方各自抛"not found"（不同资源文案不同）；</li>
 *   <li>资源存在但不是你的 → **403**（任务卡口径：跨 user 一律 403）。</li>
 * </ul>
 *
 * <p>{@code currentUserId} 为空表示系统上下文（内部接口、定时任务、IM 通道），
 * 不做归属判定——这条链路已经有内部令牌把关，不能被用户伪造。</p>
 */
public final class OwnershipGuard {

    private OwnershipGuard() {
    }

    public static void check(String currentUserId, String ownerId, String resource) {
        if (currentUserId == null || currentUserId.isBlank()) {
            return;
        }
        if (ownerId == null || ownerId.isBlank()) {
            return;
        }
        if (!currentUserId.equals(ownerId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "无权访问他人的" + resource);
        }
    }

    public static boolean owns(String currentUserId, String ownerId) {
        return currentUserId != null && currentUserId.equals(ownerId);
    }
}
