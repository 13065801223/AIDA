package com.aida.schedule.domain;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.BitSet;

/**
 * 5 段式 cron（分 时 日 月 周）的解析与下一次触发时间计算。
 *
 * <p>为什么自己写而不是用 Spring 的 {@code CronExpression}：后者是 **6 段**
 * （秒 分 时 日 月 周），而本项目的口径是"用户填的是标准 5 段 cron"
 * （和 Linux crontab 一致）。硬把 5 段塞给 6 段解析器会得到"秒=分"这种
 * 静默错位——错得还很隐蔽。自己写 150 行，换来语义明确、可单测。</p>
 *
 * <p>支持：{@code *}、{@code *}{@code /n}、{@code a-b}、{@code a-b/n}、
 * 逗号列表。**不支持**月份/星期的英文缩写与 {@code @daily} 这类宏——
 * 这些是"额外语法"，加上去就得解释"为什么 MON 可以而星期天写 7 不行"。</p>
 *
 * <p>日与周同时被限定时按 Vixie cron 的语义取**或**（任一匹配即触发），
 * 这是唯一与 crontab 行为一致的解，其他解释都会让用户觉得"我的表达式没生效"。</p>
 */
public final class CronExpression {

    private static final int MAX_YEARS = 4;

    private final BitSet minutes = new BitSet(60);
    private final BitSet hours = new BitSet(24);
    private final BitSet daysOfMonth = new BitSet(32);
    private final BitSet months = new BitSet(13);
    private final BitSet daysOfWeek = new BitSet(7);
    private final boolean domRestricted;
    private final boolean dowRestricted;
    private final String source;

    private CronExpression(String source, String minute, String hour, String dom, String month, String dow) {
        this.source = source;
        parseInto(minutes, minute, 0, 59);
        parseInto(hours, hour, 0, 23);
        parseInto(daysOfMonth, dom, 1, 31);
        parseInto(months, month, 1, 12);
        parseInto(daysOfWeek, dow, 0, 7);
        if (daysOfWeek.get(7)) {
            daysOfWeek.set(0);
            daysOfWeek.clear(7);
        }
        this.domRestricted = !"*".equals(dom.trim());
        this.dowRestricted = !"*".equals(dow.trim());
    }

    public static CronExpression parse(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("cron 不能为空");
        }
        String[] parts = expression.trim().split("\\s+");
        if (parts.length != 5) {
            throw new IllegalArgumentException(
                    "cron 必须是 5 段（分 时 日 月 周），当前 " + parts.length + " 段：" + expression);
        }
        try {
            return new CronExpression(expression.trim(), parts[0], parts[1], parts[2], parts[3], parts[4]);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("cron 不合法（" + expression + "）：" + ex.getMessage(), ex);
        }
    }

    private static void parseInto(BitSet target, String field, int min, int max) {
        for (String piece : field.split(",")) {
            String token = piece.trim();
            if (token.isEmpty()) {
                throw new IllegalArgumentException("存在空字段");
            }
            int step = 1;
            int slash = token.indexOf('/');
            if (slash >= 0) {
                step = parseInt(token.substring(slash + 1), 1, max, "步长");
                token = token.substring(0, slash).trim();
            }
            int from;
            int to;
            if ("*".equals(token)) {
                from = min;
                to = max;
            } else if (token.contains("-")) {
                String[] range = token.split("-", 2);
                from = parseInt(range[0], min, max, "起始值");
                to = parseInt(range[1], min, max, "结束值");
            } else {
                from = parseInt(token, min, max, "取值");
                // a/n 视为 a-max/n（与 crontab 一致）
                to = slash >= 0 ? max : from;
            }
            if (from > to) {
                throw new IllegalArgumentException("区间起点大于终点：" + piece);
            }
            for (int value = from; value <= to; value += step) {
                target.set(value);
            }
        }
    }

    private static int parseInt(String raw, int min, int max, String label) {
        int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " 不是数字：" + raw);
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(label + " 超出范围 " + min + "-" + max + "：" + value);
        }
        return value;
    }

    /** 下一次触发时间（严格晚于 {@code after}）。4 年内无解直接报错，不允许静默返回 null。 */
    public LocalDateTime next(LocalDateTime after) {
        LocalDateTime cursor = after.truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
        LocalDateTime limit = after.plusYears(MAX_YEARS);
        while (cursor.isBefore(limit)) {
            if (!months.get(cursor.getMonthValue())) {
                cursor = cursor.toLocalDate().withDayOfMonth(1).plusMonths(1).atStartOfDay();
                continue;
            }
            if (!dayMatches(cursor.toLocalDate())) {
                cursor = cursor.toLocalDate().plusDays(1).atStartOfDay();
                continue;
            }
            if (!hours.get(cursor.getHour())) {
                cursor = cursor.plusHours(1).truncatedTo(ChronoUnit.HOURS);
                continue;
            }
            if (!minutes.get(cursor.getMinute())) {
                cursor = cursor.plusMinutes(1);
                continue;
            }
            return cursor.withSecond(0).withNano(0);
        }
        throw new IllegalStateException("未来 " + MAX_YEARS + " 年内没有匹配时间：" + source);
    }

    private boolean dayMatches(java.time.LocalDate date) {
        boolean domHit = daysOfMonth.get(date.getDayOfMonth());
        // Java: 周一=1…周日=7；cron: 周日=0
        boolean dowHit = daysOfWeek.get(date.getDayOfWeek().getValue() % 7);
        if (domRestricted && dowRestricted) {
            return domHit || dowHit;
        }
        if (domRestricted) {
            return domHit;
        }
        if (dowRestricted) {
            return dowHit;
        }
        return true;
    }

    public String source() {
        return source;
    }

    /** 仅用于日志与接口回显，不是给机器解析的。 */
    public String describe() {
        return "每 " + describeSet(minutes) + " 分钟，在 " + describeSet(hours) + " 点，"
                + "日期 " + describeSet(daysOfMonth) + "，月份 " + describeSet(months)
                + "，星期 " + describeSet(daysOfWeek);
    }

    private static String describeSet(BitSet set) {
        if (set.cardinality() == 0) {
            return "(无)";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (int i = set.nextSetBit(0); i >= 0; i = set.nextSetBit(i + 1)) {
            if (count > 0) {
                sb.append(',');
            }
            sb.append(i);
            count++;
            if (count >= 12) {
                sb.append("…");
                break;
            }
        }
        return sb.toString();
    }

    /** 便于单测/接口直接拿"下一次"文本。 */
    public String nextText(LocalDateTime after) {
        return next(after).toString();
    }
}
