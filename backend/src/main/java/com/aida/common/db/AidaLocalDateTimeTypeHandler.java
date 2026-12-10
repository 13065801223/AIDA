package com.aida.common.db;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/**
 * 双方言时间映射（SPEC §6.1：时间统一 UTC 存 DATETIME/TEXT）。
 *
 * <p>为什么需要它：MyBatis 自带的 {@code LocalDateTimeTypeHandler} 用
 * {@code rs.getObject(column, LocalDateTime.class)}，而 SQLite（xerial）对 TEXT 列
 * 不支持这个转换，桌面版会在**第一次查询时**抛异常。MySQL 的 DATETIME 也完全可以
 * 按字符串读写，所以这里统一成"字符串进、字符串出"：</p>
 *
 * <pre>
 * 写入：2026-11-29 18:30:00.123   （SQLite 存 TEXT，MySQL 隐式转 DATETIME(3)）
 * 读取：兼容 "yyyy-MM-dd HH:mm:ss[.SSS]" 与 ISO "2026-11-29T18:30:00.123"
 * </pre>
 *
 * <p>注册方式见 {@code mybatis-plus.type-handlers-package}；它同时作用于两套方言，
 * 避免"dev 正常、desktop 才炸"这类只有装机时才暴露的问题。</p>
 */
@MappedTypes(LocalDateTime.class)
public class AidaLocalDateTimeTypeHandler extends BaseTypeHandler<LocalDateTime> {

    /** 输出格式：毫秒固定三位，SQLite 按字符串排序仍保持时间顺序。 */
    private static final DateTimeFormatter OUT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, LocalDateTime parameter, JdbcType jdbcType)
            throws SQLException {
        ps.setString(i, OUT.format(parameter));
    }

    @Override
    public LocalDateTime getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return parse(rs.getString(columnName));
    }

    @Override
    public LocalDateTime getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return parse(rs.getString(columnIndex));
    }

    @Override
    public LocalDateTime getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return parse(cs.getString(columnIndex));
    }

    /**
     * 宽容解析：库里可能有历史格式（无毫秒、ISO 的 T 分隔），读不出来时返回 null
     * 而不是抛异常——一行时间字段格式异常不该让整个列表接口 500。
     */
    static LocalDateTime parse(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.length() > 10 && text.charAt(10) == 'T') {
            try {
                return LocalDateTime.parse(text);
            } catch (DateTimeParseException ignored) {
                // 落到下面的空格格式
            }
        }
        String normalized = text.length() == 10 ? text + " 00:00:00" : text;
        try {
            return LocalDateTime.parse(normalized, OUT);
        } catch (DateTimeParseException ignored) {
            // 没有毫秒的写法：2026-11-29 18:30:00
        }
        try {
            return LocalDateTime.parse(normalized, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (DateTimeParseException ex) {
            return null;
        }
    }
}
