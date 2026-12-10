package com.aida.config;

import com.aida.common.db.SqliteMigrator;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * desktop profile 的数据源：SQLite 单文件 + 自研迁移执行器（SPEC §2.2）。
 *
 * <p>为什么自己建 DataSource 而不是让 Boot 自动配置：迁移必须在**任何 Mapper
 * 拿到连接之前**完成。Flyway 是靠 {@code FlywayMigrationInitializer} 与
 * {@code DataSource} 的依赖顺序保证这一点的，而 SQLite 没有 Flyway 支持；
 * 在构造 DataSource 的 Bean 方法里跑迁移，顺序天然成立，不需要额外的
 * {@code @DependsOn} 网。</p>
 *
 * <p>数据目录不存在时先建目录：Hikari 不会替我们创建父目录，缺目录会得到
 * "path does not exist" 这种与配置无关的报错。</p>
 */
@Configuration
@Profile("desktop")
public class DesktopDataSourceConfig {

    private static final Logger log = LoggerFactory.getLogger(DesktopDataSourceConfig.class);

    @Bean
    @Primary
    public DataSource dataSource(DataSourceProperties properties, AidaProperties aida, Environment environment) {
        Path dataDir = Path.of(aida.getDataDir() == null || aida.getDataDir().isBlank()
                ? System.getProperty("user.home") + "/.aida" : aida.getDataDir());
        try {
            Files.createDirectories(dataDir);
        } catch (IOException ex) {
            throw new IllegalStateException("无法创建数据目录：" + dataDir + "（" + ex.getMessage() + "）", ex);
        }

        HikariDataSource dataSource = properties.initializeDataSourceBuilder()
                .type(HikariDataSource.class)
                .build();
        // 把 application-desktop.yml 里的 spring.datasource.hikari.* 绑进来
        // （自建 Bean 不会经过 Boot 的 DataSourceConfiguration.Hikari）
        Binder.get(environment).bind("spring.datasource.hikari", Bindable.ofInstance(dataSource));

        log.info("desktop 数据源：SQLite {}（pool={}）", properties.getUrl(), dataSource.getMaximumPoolSize());
        SqliteMigrator.migrate(dataSource, "classpath*:db/migration/sqlite/V*.sql");
        return dataSource;
    }
}
