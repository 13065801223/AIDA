package com.aida.knowledge.domain;

import java.util.Locale;

/**
 * 文件真实类型校验（M3.5）：只看文件头，不相信扩展名与客户端声明的 mime。
 *
 * <p>为什么上传阶段还要校验一次：把 {@code a.exe} 改名成 {@code a.png} 的成本是 0，
 * 而后面所有环节（图片内联、zip 解压、解析库）都会按"它是 png"来处理。
 * 魔数校验把"我以为它是图片"变成"它确实是图片"。</p>
 *
 * <p>docx / xlsx 都是 zip，这里只验证"是 zip"：要区分两者得读中央目录里的
 * {@code [Content_Types].xml}，属于解析阶段的事；改错后缀的文档会在解析时
 * 失败并**只影响这一个附件**（P2 的失败隔离），不会污染整条消息。</p>
 */
public final class FileSignature {

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] PDF = {'%', 'P', 'D', 'F'};
    private static final byte[] ZIP = {'P', 'K', 0x03, 0x04};

    private FileSignature() {
    }

    /**
     * @param extension 小写扩展名（不含点）
     * @param head      文件前若干字节
     * @return true = 头部与扩展名相符；未知扩展名返回 false（调用方已有白名单，走到这里即异常）
     */
    public static boolean matches(String extension, byte[] head) {
        if (extension == null || head == null) {
            return false;
        }
        return switch (extension.toLowerCase(Locale.ROOT)) {
            case "png" -> startsWith(head, PNG);
            case "jpg", "jpeg" -> startsWith(head, JPEG);
            case "webp" -> webp(head);
            case "pdf" -> startsWith(head, PDF);
            case "docx", "xlsx" -> startsWith(head, ZIP);
            default -> false;
        };
    }

    private static boolean startsWith(byte[] head, byte[] signature) {
        if (head.length < signature.length) {
            return false;
        }
        for (int index = 0; index < signature.length; index++) {
            if (head[index] != signature[index]) {
                return false;
            }
        }
        return true;
    }

    /** WEBP 的魔数是 RIFF....WEBP（中间 4 字节是文件长度）。 */
    private static boolean webp(byte[] head) {
        if (head.length < 12) {
            return false;
        }
        return head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F'
                && head[8] == 'W' && head[9] == 'E' && head[10] == 'B' && head[11] == 'P';
    }
}
