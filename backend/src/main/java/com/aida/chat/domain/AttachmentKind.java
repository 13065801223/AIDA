package com.aida.chat.domain;

import java.util.Locale;

/**
 * 聊天附件类型（M3.5）。
 *
 * <p>刻意只开四种：图片、PDF、DOCX、XLSX。zip / 视频 / 音频不在范围内——
 * 能上传却读不懂，比直接拒绝更糟（这是 M3 白名单收缩时得出的同一条结论）。</p>
 *
 * <p>{@code code} 是落库与对外协议里的值，{@code extension} 是判定依据；
 * 两者分开是因为前端可能传大写扩展名，而库里必须只有一个写法。</p>
 */
public enum AttachmentKind {

    IMAGE("image", "图片"),
    PDF("pdf", "PDF"),
    DOCX("docx", "Word"),
    XLSX("xlsx", "Excel");

    private final String code;
    private final String label;

    AttachmentKind(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public boolean isImage() {
        return this == IMAGE;
    }

    /** 按文件扩展名判定；不支持的类型返回 null（调用方给出明确错误）。 */
    public static AttachmentKind fromExtension(String extension) {
        if (extension == null) {
            return null;
        }
        return switch (extension.toLowerCase(Locale.ROOT)) {
            case "png", "jpg", "jpeg", "webp" -> IMAGE;
            case "pdf" -> PDF;
            case "docx" -> DOCX;
            case "xlsx" -> XLSX;
            default -> null;
        };
    }

    /** 解析协议里的 code；非法值返回 null，由调用方拒绝而不是静默降级。 */
    public static AttachmentKind fromCode(String code) {
        if (code == null) {
            return null;
        }
        for (AttachmentKind kind : values()) {
            if (kind.code.equalsIgnoreCase(code.trim())) {
                return kind;
            }
        }
        return null;
    }
}
