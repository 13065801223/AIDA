package com.aida.config;

import com.aida.chat.store.ChatSessionEntity;
import com.aida.chat.store.ChatSessionMapper;
import com.aida.common.Ulid;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * desktop profile 的真实上下文测试（M5-P6）。
 *
 * <p>只测"能不能起"是不够的：真正会炸的是 **MyBatis 的时间映射**——
 * MySQL 的 DATETIME 能直接 {@code getObject(LocalDateTime.class)}，SQLite 的 TEXT 不能。
 * 这条用例插入一条带毫秒的会话再读回来，把 {@code AidaLocalDateTimeTypeHandler}
 * 钉在真实链路上，而不是只做单元测试。</p>
 *
 * <p>同时验证：desktop 下没有 Redis/RabbitMQ 也能起来（自动配置已排除）、
 * SQLite 迁移在 Spring 启动阶段完成、逻辑删除字段可写。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.profiles.active=desktop",
        "spring.datasource.driver-class-name=org.sqlite.JDBC",
        "aida.security.jwt-secret=desktop-test-jwt-secret-0123456789abcdef",
        "aida.agent.base-url=http://127.0.0.1:18000",
        "aida.agent.internal-token=desktop-test-internal-token-0123456789abcdef",
        "aida.auth.single-user.username=desktop-test",
        "aida.auth.desktop.enabled=false",
        "aida.infra.probe.enabled=false",
        "aida.schedule.initial-delay-ms=600000"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DesktopProfileContextTest {

    /** 不用 @TempDir：JUnit 的临时目录清理发生在 Spring 上下文关闭之前，SQLite 文件还锁着。 */
    private static final Path TEMP_DIR = createTempDir();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + TEMP_DIR.resolve("ctx.db"));
        registry.add("aida.data-dir", () -> TEMP_DIR.toString());
    }

    @Autowired
    private ChatSessionMapper sessions;

    @Autowired
    private DataSource dataSource;

    private static Path createTempDir() {
        try {
            return Files.createTempDirectory("aida-desktop-ctx-");
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @AfterAll
    void cleanup() throws IOException {
        if (dataSource instanceof HikariDataSource hikari) {
            hikari.close();
        }
        try (var files = Files.walk(TEMP_DIR)) {
            files.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Windows 上仍可能被驱动句柄占用，留给系统临时目录清理
                }
            });
        }
    }

    @Test
    @DisplayName("SQLite 下 MyBatis 能读写 LocalDateTime（含毫秒），逻辑删除字段可写")
    void localDateTimeRoundTrip() {
        ChatSessionEntity entity = new ChatSessionEntity();
        entity.setId(Ulid.next());
        entity.setUserId("01HZZZZZZZZZZZZZZZZZZZZZZZ");
        entity.setTitle("desktop 时间映射");
        entity.setEntry("WEB");
        entity.setStatus("ACTIVE");
        entity.setArchived(false);
        entity.setPermissionMode("STRICT");
        LocalDateTime moment = LocalDateTime.of(2026, 12, 2, 15, 30, 1, 123_000_000);
        entity.setLastMessageAt(moment);
        entity.setCreatedAt(moment);
        entity.setUpdatedAt(moment);
        entity.setDelStatus(0);

        assertThat(sessions.insert(entity)).isEqualTo(1);

        ChatSessionEntity loaded = sessions.selectById(entity.getId());
        assertThat(loaded).isNotNull();
        assertThat(loaded.getLastMessageAt()).isEqualTo(moment);
        assertThat(loaded.getCreatedAt()).isEqualTo(moment);
        assertThat(loaded.getDelStatus()).isZero();
    }
}
