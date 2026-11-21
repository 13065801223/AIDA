package com.aida.common.event;

/**
 * 一次上传完成（M3.5）。
 *
 * <p>为什么用事件而不是让 {@code FileService} 直接调 chat 的 Service：
 * ADR-0001 §4 禁止 feature 之间依赖内部实现。上传属于 knowledge，附件属于 chat，
 * 两者只需要知道"这份文件传完了"，方向与 M3 的 {@code CitationsEvent} 一致。</p>
 *
 * @param purpose   KB / CHAT —— chat 侧只关心 CHAT
 * @param extension 小写扩展名；chat 侧据此判定 image / pdf / docx / xlsx
 *                  （knowledge 不认识 chat 的类型枚举，也不该认识）
 */
public record FileCompletedEvent(
        String fileId,
        String userId,
        String purpose,
        String name,
        String mime,
        long sizeBytes,
        String extension
) {
}
