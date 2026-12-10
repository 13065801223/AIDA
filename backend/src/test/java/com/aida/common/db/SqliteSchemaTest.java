package com.aida.common.db;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 双迁移目录的"不漂移"测试（M5-P6）。
 *
 * <p>三件事必须被钉住，否则只会在装机那天才暴露：</p>
 * <ol>
 *   <li>SQLite 脚本能完整应用到空库（语法/顺序/触发器）；</li>
 *   <li>SQLite 的每张表、每一列都能在 MySQL 脚本里找到对应（列数不一致 =
 *       实体在某一边找不到字段）；</li>
 *   <li>重复执行不会重复建表（迁移器自己记 history）。</li>
 * </ol>
 */
class SqliteSchemaTest {

    private static final Pattern CREATE_TABLE = Pattern.compile(
            "CREATE\\s+TABLE\\s+`?([a-zA-Z0-9_]+)`?\\s*\\(", Pattern.CASE_INSENSITIVE);

    /** 只匹配加列；ADD KEY / ADD UNIQUE / ADD INDEX 后面不是反引号列名，自然被排除。 */
    private static final Pattern ALTER_TABLE = Pattern.compile(
            "ALTER\\s+TABLE\\s+`?([a-zA-Z0-9_]+)`?", Pattern.CASE_INSENSITIVE);

    private static final Pattern ADD_COLUMN = Pattern.compile(
            "ADD\\s+(?:COLUMN\\s+)?`([a-zA-Z0-9_]+)`", Pattern.CASE_INSENSITIVE);

    @TempDir
    Path tempDir;

    private HikariDataSource dataSource;

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    @DisplayName("SQLite 迁移能应用到空库，且与 MySQL 脚本列级对齐")
    void migratesAndMatchesMysqlSchema() throws Exception {
        dataSource = new HikariDataSource();
        dataSource.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("schema.db"));
        dataSource.setDriverClassName("org.sqlite.JDBC");
        dataSource.setMaximumPoolSize(1);

        SqliteMigrator.migrate(dataSource, "classpath*:db/migration/sqlite/V*.sql");

        Map<String, Set<String>> sqlite = readSqliteSchema();
        Map<String, Set<String>> mysql = parseMysqlSchema();

        assertThat(sqlite).as("SQLite 至少要有 MySQL 里的全部业务表")
                .containsKeys(mysql.keySet().toArray(String[]::new));
        for (Map.Entry<String, Set<String>> entry : mysql.entrySet()) {
            assertThat(sqlite.get(entry.getKey()))
                    .as("表 %s 的列在 SQLite 与 MySQL 之间不一致", entry.getKey())
                    .containsExactlyInAnyOrderElementsOf(entry.getValue());
        }

        // 迁移记录：迁移目录里有几个脚本就应有几行
        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(migrationCount());
        }
    }

    @Test
    @DisplayName("重复执行迁移是幂等的")
    void migrateTwiceIsIdempotent() throws Exception {
        dataSource = new HikariDataSource();
        dataSource.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("idempotent.db"));
        dataSource.setDriverClassName("org.sqlite.JDBC");
        dataSource.setMaximumPoolSize(1);

        SqliteMigrator.migrate(dataSource, "classpath*:db/migration/sqlite/V*.sql");
        SqliteMigrator.migrate(dataSource, "classpath*:db/migration/sqlite/V*.sql");

        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM flyway_schema_history")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(migrationCount());
        }
    }

    @Test
    @DisplayName("分号切分：注释与字符串里的分号不打断语句")
    void splitStatementsHandlesCommentsAndQuotes() {
        String script = """
                -- 注释里的分号; 不该切
                CREATE TABLE a (id TEXT);
                /* 块注释; 也不该切 */
                INSERT INTO a VALUES ('x;y');
                INSERT INTO a VALUES ('it''s');
                """;
        List<String> statements = SqliteMigrator.splitStatements(script);
        assertThat(statements).hasSize(3);
        assertThat(statements.get(1)).contains("'x;y'");
        assertThat(statements.get(2)).contains("'it''s'");
    }

    // ------------------------------------------------------------------ 解析

    private Map<String, Set<String>> readSqliteSchema() throws Exception {
        Map<String, Set<String>> tables = new LinkedHashMap<>();
        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")) {
            List<String> names = new ArrayList<>();
            while (rs.next()) {
                names.add(rs.getString(1));
            }
            for (String name : names) {
                if (name.startsWith("flyway_") || name.startsWith("sqlite_")) {
                    continue;
                }
                Set<String> columns = new LinkedHashSet<>();
                try (Statement inner = conn.createStatement();
                     ResultSet cols = inner.executeQuery("PRAGMA table_info(" + name + ")")) {
                    while (cols.next()) {
                        columns.add(cols.getString("name").toLowerCase());
                    }
                }
                tables.put(name, columns);
            }
        }
        return tables;
    }

    /** V10__xxx.sql -> 10。 */
    private static int versionOf(Path path) {
        Matcher matcher = Pattern.compile("^V(\\d+)__").matcher(path.getFileName().toString());
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : Integer.MAX_VALUE;
    }

    /** 从 mysql/ 目录的 DDL 里抽 (表 → 列)，忽略索引/约束行。 */
    private Map<String, Set<String>> parseMysqlSchema() throws Exception {
        Path dir = Path.of("src/main/resources/db/migration/mysql");
        Map<String, Set<String>> tables = new LinkedHashMap<>();
        try (var files = Files.list(dir)) {
            // 必须按版本号数字排序：字符串排序会把 V10/V11 排到 V1 前面，
            // 于是"给 V1 建的表加列"的 ALTER 先于建表执行，被静默跳过
            for (Path file : files.filter(p -> p.getFileName().toString().endsWith(".sql"))
                    .sorted(java.util.Comparator.comparingInt(SqliteSchemaTest::versionOf)).toList()) {
                String sql = Files.readString(file, StandardCharsets.UTF_8);
                parseMysqlScript(sql, tables);
            }
        }
        assertThat(tables).as("至少解析出 20 张表").hasSizeGreaterThanOrEqualTo(20);
        return tables;
    }

    private static int migrationCount() throws Exception {
        return new PathMatchingResourcePatternResolver()
                .getResources("classpath*:db/migration/sqlite/V*.sql").length;
    }

    private void parseMysqlScript(String sql, Map<String, Set<String>> tables) {
        Matcher matcher = CREATE_TABLE.matcher(sql);
        while (matcher.find()) {
            String table = matcher.group(1).toLowerCase();
            int start = matcher.end();
            int depth = 1;
            int index = start;
            while (index < sql.length() && depth > 0) {
                char c = sql.charAt(index);
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                }
                index++;
            }
            String body = sql.substring(start, Math.max(start, index - 1));
            Set<String> columns = new LinkedHashSet<>();
            for (String rawLine : body.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("--") || !line.startsWith("`")) {
                    continue;
                }
                int end = line.indexOf('`', 1);
                if (end > 1) {
                    columns.add(line.substring(1, end).toLowerCase());
                }
            }
            tables.put(table, columns);
        }
        // 后续版本用 ALTER TABLE ... ADD COLUMN 补列（V2/V3/V6/V8/V9/V11）。
        // 一条 ALTER 里可能有多组 ADD，所以先按语句切，再在语句内全局找 ADD。
        for (String statement : sql.split(";")) {
            Matcher alter = ALTER_TABLE.matcher(statement);
            if (!alter.find()) {
                continue;
            }
            Set<String> columns = tables.get(alter.group(1).toLowerCase());
            if (columns == null) {
                continue;
            }
            Matcher add = ADD_COLUMN.matcher(statement);
            while (add.find()) {
                columns.add(add.group(1).toLowerCase());
            }
        }
    }
}
