package com.aida.schedule.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 5 段 cron 的解析与下一次触发时间。
 *
 * <p>这些用例锁的是"跟 crontab 一致"这件事：字段顺序、步长、日/周的或语义、
 * 严格晚于当前时刻。任何一条变了，用户的表达式就会在不该跑的时候跑。</p>
 */
class CronExpressionTest {

    private static final LocalDateTime MON_2026_11_16_0830 = LocalDateTime.of(2026, 11, 16, 8, 30);

    @Test
    @DisplayName("每天 9:00：当天还没到就取今天")
    void dailyNine() {
        CronExpression cron = CronExpression.parse("0 9 * * *");
        assertThat(cron.next(MON_2026_11_16_0830)).isEqualTo(LocalDateTime.of(2026, 11, 16, 9, 0));
    }

    @Test
    @DisplayName("每天 9:00：刚好 9:00 时取明天（严格晚于）")
    void strictlyAfter() {
        CronExpression cron = CronExpression.parse("0 9 * * *");
        assertThat(cron.next(LocalDateTime.of(2026, 11, 16, 9, 0)))
                .isEqualTo(LocalDateTime.of(2026, 11, 17, 9, 0));
    }

    @Test
    @DisplayName("*/15：按步长对齐到下一个刻钟")
    void stepMinutes() {
        CronExpression cron = CronExpression.parse("*/15 * * * *");
        assertThat(cron.next(LocalDateTime.of(2026, 11, 16, 10, 7)))
                .isEqualTo(LocalDateTime.of(2026, 11, 16, 10, 15));
    }

    @Test
    @DisplayName("每周日 3:00：0 表示周日（不是周一）")
    void sundayMapping() {
        CronExpression cron = CronExpression.parse("0 3 * * 0");
        LocalDateTime next = cron.next(MON_2026_11_16_0830);
        assertThat(next).isEqualTo(LocalDateTime.of(2026, 11, 22, 3, 0));
        assertThat(next.getDayOfWeek().getValue()).isEqualTo(7); // Java 的周日=7
    }

    @Test
    @DisplayName("每月 1 日：跨月计算")
    void monthlyFirst() {
        CronExpression cron = CronExpression.parse("30 8 1 * *");
        assertThat(cron.next(LocalDateTime.of(2026, 11, 16, 9, 0)))
                .isEqualTo(LocalDateTime.of(2026, 12, 1, 8, 30));
    }

    @Test
    @DisplayName("日与周同时限定时取或：13 号或周五，先到先算")
    void dayOrWeekday() {
        CronExpression cron = CronExpression.parse("0 0 13 * 5");
        // 2026-11-20 是周五，早于 12-13
        assertThat(cron.next(MON_2026_11_16_0830))
                .isEqualTo(LocalDateTime.of(2026, 11, 20, 0, 0));
    }

    @Test
    @DisplayName("闰日：2 月 29 日要跳到下一个闰年")
    void leapDay() {
        CronExpression cron = CronExpression.parse("0 0 29 2 *");
        assertThat(cron.next(MON_2026_11_16_0830))
                .isEqualTo(LocalDateTime.of(2028, 2, 29, 0, 0));
    }

    @Test
    @DisplayName("列表 + 区间：1,15 与 9-11 点")
    void listAndRange() {
        CronExpression cron = CronExpression.parse("0 9-11 1,15 * *");
        assertThat(cron.next(MON_2026_11_16_0830))
                .isEqualTo(LocalDateTime.of(2026, 12, 1, 9, 0));
    }

    @Test
    @DisplayName("非法表达式当场拒绝，而不是静默算出一个时间")
    void rejectsInvalid() {
        assertThatThrownBy(() -> CronExpression.parse("0 9 * *")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CronExpression.parse("0 9 * * * *")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CronExpression.parse("60 9 * * *")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CronExpression.parse("0 9 * * abc")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CronExpression.parse("10-5 * * * *")).isInstanceOf(IllegalArgumentException.class);
    }
}
