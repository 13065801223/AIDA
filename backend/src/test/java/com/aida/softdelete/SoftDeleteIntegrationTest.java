package com.aida.softdelete;

import com.aida.common.Ulid;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.run.entity.AgentRunEntity;
import com.aida.run.mapper.AgentRunMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 软删除 + 账号分离的集成验证（Testcontainers MySQL 8.4）。
 *
 * <p>覆盖：删除后行仍在且记人 / 默认查询过滤 / 会话级联删消息 / 应用账号 DELETE 被拒、
 * 但对 run_event 放行。</p>
 */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "spring.autoconfigure.exclude="
                        + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                        + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
                "aida.security.jwt-secret=0123456789abcdef0123456789abcdef",
                "aida.security.echo-permit-all=false",
                "aida.agent.base-url=http://agent.invalid",
                "aida.agent.internal-token=0123456789abcdef0123456789abcdef",
                "aida.auth.single-user.username=tester",
                "aida.auth.single-user.password-hash=$2a$10$abcdefghijklmnopqrstuv",
                "aida.infra.probe.enabled=false",
                "management.health.redis.enabled=false"
        })
class SoftDeleteIntegrationTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.4"))
            .withDatabaseName("aida")
            .withUsername("aida_app")
            .withPassword("aida_app_pwd")
            // 本机 Docker/内存紧张时 MySQL 首次初始化可能超过默认 120s，留足余量
            .withStartupTimeout(Duration.ofMinutes(5));

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.flyway.user", MYSQL::getUsername);
        registry.add("spring.flyway.password", MYSQL::getPassword);
    }

    @Autowired
    private SoftDeleteService softDeleteService;

    @Autowired
    private AgentRunMapper agentRunMapper;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    @DisplayName("软删除后物理行仍在，del_status=1 且 del_by 记录操作人")
    void softDeleteKeepsRowAndOperator() {
        String runId = insertRun();

        int affected = softDeleteService.markDeleted(SoftDeleteTable.AGENT_RUN, runId, "user-001");

        assertThat(affected).isEqualTo(1);
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT del_status, del_by FROM agent_run WHERE id = ?", runId);
        // MySQL 驱动默认把 TINYINT(1) 映射成 Boolean，这里两种形态都接受
        assertThat(isDeletedFlag(row.get("del_status"))).isTrue();
        assertThat(row.get("del_by")).isEqualTo("user-001");

        // MyBatis-Plus 逻辑删除生效：selectById 已经查不到
        assertThat(agentRunMapper.selectById(runId)).isNull();

        // 幂等：再删一次不再命中
        assertThat(softDeleteService.markDeleted(SoftDeleteTable.AGENT_RUN, runId, "user-001")).isZero();
    }

    @Test
    @DisplayName("列表查询看不到已删数据，直接 SQL 仍能看到")
    void defaultQueryHidesDeletedRows() {
        String kept = insertRun();
        String removed = insertRun();
        softDeleteService.markDeleted(SoftDeleteTable.AGENT_RUN, removed, "user-002");

        List<AgentRunEntity> visible = agentRunMapper.selectList(
                Wrappers.<AgentRunEntity>lambdaQuery().in(AgentRunEntity::getId, List.of(kept, removed)));

        assertThat(visible).extracting(AgentRunEntity::getId).containsExactly(kept);

        Integer rawCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_run WHERE id IN (?, ?)", Integer.class, kept, removed);
        assertThat(rawCount).as("物理行数不变").isEqualTo(2);
    }

    @Test
    @DisplayName("删除会话时级联软删该会话下所有消息")
    void deleteSessionCascadesMessages() {
        String sessionId = Ulid.next();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO chat_session (id, user_id, title, entry, status, archived, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                sessionId, "user-003", "测试会话", "WEB", "ACTIVE", 0, now, now);
        for (int seq = 1; seq <= 3; seq++) {
            jdbc.update("INSERT INTO chat_message (id, session_id, seq, role, content, content_type, created_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?)",
                    Ulid.next(), sessionId, seq, "user", "msg-" + seq, "text", now);
        }

        SoftDeleteService.SessionDeleteResult result = softDeleteService.deleteSession(sessionId, "user-003");

        assertThat(result.sessionRows()).isEqualTo(1);
        assertThat(result.messageRows()).isEqualTo(3);
        assertThat(count("SELECT COUNT(*) FROM chat_message WHERE session_id = ? AND del_status = 0", sessionId))
                .as("该会话下未删除的消息").isZero();
        assertThat(count("SELECT COUNT(*) FROM chat_message WHERE session_id = ?", sessionId))
                .as("物理消息行数不变").isEqualTo(3);
    }

    @Test
    @DisplayName("应用账号执行 DELETE 被拒，但可清理 run_event")
    void appAccountCannotDeleteButCanPurgeRunEvent() throws Exception {
        String db = MYSQL.getDatabaseName();
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement statement = root.createStatement()) {
            statement.execute("CREATE USER IF NOT EXISTS 'aida_app_probe'@'%' IDENTIFIED BY 'Probe_pwd_2026'");
            statement.execute("REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'aida_app_probe'@'%'");
            statement.execute("GRANT SELECT, INSERT, UPDATE ON `" + db + "`.* TO 'aida_app_probe'@'%'");
            statement.execute("GRANT DELETE ON `" + db + "`.`run_event` TO 'aida_app_probe'@'%'");
            statement.execute("FLUSH PRIVILEGES");
        }

        try (Connection app = DriverManager.getConnection(MYSQL.getJdbcUrl(), "aida_app_probe", "Probe_pwd_2026");
             Statement statement = app.createStatement()) {
            assertThatThrownBy(() -> statement.executeUpdate("DELETE FROM agent_run WHERE id = 'not-exists'"))
                    .as("应用账号不该有 agent_run 的 DELETE 权限")
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("denied");

            assertThat(statement.executeUpdate("DELETE FROM run_event WHERE id = 'not-exists'"))
                    .as("run_event 是白名单例外，DELETE 应放行（0 行也说明没被权限拦）")
                    .isZero();
        }
    }

    private String insertRun() {
        String runId = Ulid.next();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO agent_run (id, entry, status, model, steps, cost, started_at, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                runId, "TEST", "COMPLETED", "echo", 1, BigDecimal.ZERO, now, now);
        return runId;
    }

    private boolean isDeletedFlag(Object value) {
        return Boolean.TRUE.equals(value) || (value instanceof Number number && number.intValue() == 1);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
