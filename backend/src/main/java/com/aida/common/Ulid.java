package com.aida.common;

import java.security.SecureRandom;
import java.time.Instant;

/**
 * ULID 生成器（26 字符 Crockford Base32，48bit 毫秒时间戳 + 80bit 随机）。
 *
 * <p>全库主键统一用它：字符串、按时间有序、桌面版数据导入服务器版不冲突，
 * 同时满足 SPEC §6.1 "禁用 AUTO_INCREMENT / IDENTITY" 的红线。</p>
 */
public final class Ulid {

    private static final char[] ENCODING = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int LENGTH = 26;

    private Ulid() {
    }

    public static String next() {
        return next(System.currentTimeMillis());
    }

    public static String next(long epochMillis) {
        char[] out = new char[LENGTH];
        long time = epochMillis;
        // 高 10 位：48bit 时间戳切成 10 组 5bit（首字符只会是 0-7）
        for (int i = 9; i >= 0; i--) {
            out[i] = ENCODING[(int) (time & 0x1F)];
            time >>>= 5;
        }
        // 低 16 位：80bit 随机
        for (int i = LENGTH - 1; i >= 10; i--) {
            out[i] = ENCODING[RANDOM.nextInt(ENCODING.length)];
        }
        return new String(out);
    }

    /**
     * 带业务前缀的标识（仅用于非库内主键，例如日志关联号）。
     * 数据库主键一律用 {@link #next()}，因为 §6.1 限制为 VARCHAR(26)。
     */
    public static String prefixed(String prefix) {
        return prefix + next();
    }

    /**
     * 从 ULID 中解析出生成时间，便于排障。
     */
    public static Instant timestampOf(String ulid) {
        if (ulid == null || ulid.length() < 10) {
            throw new IllegalArgumentException("illegal ulid: " + ulid);
        }
        long time = 0L;
        for (int i = 0; i < 10; i++) {
            int digit = decode(ulid.charAt(i));
            time = (time << 5) | digit;
        }
        return Instant.ofEpochMilli(time);
    }

    private static int decode(char c) {
        for (int i = 0; i < ENCODING.length; i++) {
            if (ENCODING[i] == c) {
                return i;
            }
        }
        throw new IllegalArgumentException("illegal ulid char: " + c);
    }
}
