package com.aida.common.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * SQLite 版迁移执行器（desktop profile）。
 *
 * <p><b>为什么不用 Flyway</b>：Flyway 社区版不提供 SQLite 支持（Maven Central 无
 * {@code flyway-database-sqlite} 构件），引入商业版或第三方扩展都会让"能构建"
 * 依赖外部授权。这里实现一个最小执行器，只做四件事：</p>
 *
 * <ol>
 *   <li>按版本号顺序读取 {@code db/migration/sqlite/V*.sql}；</li>
 *   <li>用与 Flyway 同名同结构的 {@code flyway_schema_history} 记录已应用版本
 *       （列名/含义一致，将来真换 Flyway 时历史不用重写）；</li>
 *   <li>校验 checksum：脚本被改过就拒绝启动，而不是"悄悄跑一半"；</li>
 *   <li>每个脚本一个事务：失败整体回滚，不留半张表。</li>
 * </ol>
 *
 * <p>只服务 desktop。dev/server 仍由 Flyway 管 MySQL，两条路径互不影响。</p>
 */
public final class SqliteMigrator {

    private static final Logger log = LoggerFactory.getLogger(SqliteMigrator.class);

    private static final Pattern FILE_PATTERN = Pattern.compile("^V(\\d+)__(.+)\\.sql$");

    private static final String HISTORY_DDL = """
            CREATE TABLE IF NOT EXISTS flyway_schema_history (
                installed_rank INTEGER NOT NULL PRIMARY KEY,
                version        TEXT,
                description    TEXT NOT NULL,
                type           TEXT NOT NULL,
                script         TEXT NOT NULL,
                checksum       INTEGER,
                installed_by   TEXT NOT NULL,
                installed_on   TEXT NOT NULL DEFAULT (strftime('%Y-%m-%d %H:%M:%f','now')),
                execution_time INTEGER NOT NULL,
                success        INTEGER NOT NULL
            )
            """;

    private SqliteMigrator() {
    }

    /**
     * @param dataSource 已构造好的 SQLite 数据源（调用方负责创建目录）
     * @param location   形如 {@code classpath*:db/migration/sqlite/V*.sql}
     */
    public static void migrate(DataSource dataSource, String location) {
        List<Migration> migrations = load(location);
        if (migrations.isEmpty()) {
            throw new IllegalStateException("没有找到 SQLite 迁移脚本：" + location);
        }

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(true);
            try (Statement st = conn.createStatement()) {
                st.execute(HISTORY_DDL);
            }
            Map<Integer, Integer> applied = readApplied(conn);
            int maxRank = readMaxRank(conn);

            int executed = 0;
            for (Migration migration : migrations) {
                Integer existing = applied.get(migration.version);
                if (existing != null) {
                    if (existing != migration.checksum) {
                        throw new IllegalStateException(("SQLite 迁移脚本已被修改：V%d（%s）。"
                                + "已应用的迁移一个字符都不能动（checksum 不一致），"
                                + "请新增 V{n}__xxx.sql 而不是改历史文件。")
                                .formatted(migration.version, migration.name));
                    }
                    continue;
                }
                maxRank = apply(conn, migration, maxRank + 1);
                executed++;
            }
            conn.setAutoCommit(originalAutoCommit);
            log.info("SQLite 迁移完成：共 {} 个脚本，本次执行 {} 个，库={}",
                    migrations.size(), executed, describe(conn));
        } catch (SQLException ex) {
            throw new IllegalStateException("SQLite 迁移失败：" + ex.getMessage(), ex);
        }
    }

    // ------------------------------------------------------------------ 内部

    private static int apply(Connection conn, Migration migration, int rank) throws SQLException {
        List<String> statements = splitStatements(migration.sql);
        long start = System.currentTimeMillis();
        boolean originalAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    st.execute(sql);
                }
            }
            long cost = System.currentTimeMillis() - start;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO flyway_schema_history
                        (installed_rank, version, description, type, script, checksum, installed_by,
                         installed_on, execution_time, success)
                    VALUES (?, ?, ?, 'SQL', ?, ?, ?, strftime('%Y-%m-%d %H:%M:%f','now'), ?, 1)
                    """)) {
                ps.setInt(1, rank);
                ps.setString(2, String.valueOf(migration.version));
                ps.setString(3, migration.description);
                ps.setString(4, migration.name);
                ps.setInt(5, migration.checksum);
                ps.setString(6, "aida-desktop");
                ps.setLong(7, cost);
                ps.executeUpdate();
            }
            conn.commit();
            log.info("SQLite 迁移 V{} {} 完成（{} 条语句，{}ms）",
                    migration.version, migration.description, statements.size(), cost);
            return rank;
        } catch (SQLException | RuntimeException ex) {
            conn.rollback();
            throw new IllegalStateException(("SQLite 迁移 V%d（%s）失败，已回滚：%s")
                    .formatted(migration.version, migration.name, ex.getMessage()), ex);
        } finally {
            conn.setAutoCommit(originalAutoCommit);
        }
    }

    private static Map<Integer, Integer> readApplied(Connection conn) throws SQLException {
        Map<Integer, Integer> applied = new HashMap<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT version, checksum FROM flyway_schema_history WHERE success = 1")) {
            while (rs.next()) {
                String version = rs.getString(1);
                if (version == null) {
                    continue;
                }
                try {
                    applied.put(Integer.parseInt(version.trim()), rs.getInt(2));
                } catch (NumberFormatException ignored) {
                    // 非本执行器写入的行（理论上不存在）：忽略，不阻塞启动
                }
            }
        }
        return applied;
    }

    private static int readMaxRank(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(installed_rank), 0) FROM flyway_schema_history")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static String describe(Connection conn) {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table'")) {
            return rs.next() ? rs.getInt(1) + " 张表" : "unknown";
        } catch (SQLException ex) {
            return "unknown";
        }
    }

    private static List<Migration> load(String location) {
        PathMatchingResourcePatternResolver resolver =
                new PathMatchingResourcePatternResolver(SqliteMigrator.class.getClassLoader());
        List<Migration> migrations = new ArrayList<>();
        try {
            for (Resource resource : resolver.getResources(location)) {
                String filename = resource.getFilename();
                if (filename == null) {
                    continue;
                }
                Matcher matcher = FILE_PATTERN.matcher(filename);
                if (!matcher.matches()) {
                    continue;
                }
                String sql = read(resource);
                CRC32 crc = new CRC32();
                crc.update(sql.getBytes(StandardCharsets.UTF_8));
                migrations.add(new Migration(Integer.parseInt(matcher.group(1)), filename,
                        matcher.group(2).replace('_', ' '), sql, (int) crc.getValue()));
            }
        } catch (IOException ex) {
            throw new IllegalStateException("读取 SQLite 迁移脚本失败：" + ex.getMessage(), ex);
        }
        migrations.sort(Comparator.comparingInt(m -> m.version));
        return migrations;
    }

    private static String read(Resource resource) throws IOException {
        try (InputStream in = resource.getInputStream()) {
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return text.startsWith("\uFEFF") ? text.substring(1) : text;
        }
    }

    /**
     * 按分号切分语句，同时剥掉 {@code --} 行注释与 {@code /* *}{@code /} 块注释。
     *
     * <p>不做完整的 SQL 解析：本项目的迁移脚本只包含 DDL 与简单 INSERT，
     * 需要处理的边界就是"注释里的分号"与"字符串里的分号/引号"。</p>
     */
    static List<String> splitStatements(String script) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int i = 0;
        int n = script.length();
        boolean inSingle = false;
        boolean inDouble = false;
        while (i < n) {
            char c = script.charAt(i);
            if (inSingle || inDouble) {
                current.append(c);
                if (c == '\'' && inSingle) {
                    if (i + 1 < n && script.charAt(i + 1) == '\'') {
                        current.append('\'');
                        i += 2;
                        continue;
                    }
                    inSingle = false;
                } else if (c == '"' && inDouble) {
                    if (i + 1 < n && script.charAt(i + 1) == '"') {
                        current.append('"');
                        i += 2;
                        continue;
                    }
                    inDouble = false;
                }
                i++;
                continue;
            }
            if (c == '\'') {
                inSingle = true;
                current.append(c);
                i++;
                continue;
            }
            if (c == '"') {
                inDouble = true;
                current.append(c);
                i++;
                continue;
            }
            if (c == '-' && i + 1 < n && script.charAt(i + 1) == '-') {
                while (i < n && script.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < n && script.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(script.charAt(i) == '*' && script.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(i + 2, n);
                continue;
            }
            if (c == ';') {
                addStatement(statements, current);
                i++;
                continue;
            }
            current.append(c);
            i++;
        }
        addStatement(statements, current);
        return statements;
    }

    private static void addStatement(List<String> statements, StringBuilder current) {
        String sql = current.toString().trim();
        if (!sql.isEmpty()) {
            statements.add(sql);
        }
        current.setLength(0);
    }

    private record Migration(int version, String name, String description, String sql, int checksum) {
    }
}
