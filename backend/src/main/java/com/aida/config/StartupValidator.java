package com.aida.config;

import com.aida.common.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 启动期配置校验（SPEC §10.2）：关键密钥/凭证缺失就拒绝启动，绝不带着空值跑起来。
 */
@Component
public class StartupValidator implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(StartupValidator.class);

    private final AidaProperties props;
    private final Environment environment;

    public StartupValidator(AidaProperties props, Environment environment) {
        this.props = props;
        this.environment = environment;
    }

    @Override
    public void afterPropertiesSet() {
        List<String> problems = new ArrayList<>();

        if (!StringUtils.hasText(props.getSecurity().getJwtSecret())
                || props.getSecurity().getJwtSecret().getBytes(StandardCharsets.UTF_8).length < 32) {
            problems.add("aida.security.jwt-secret 缺失或长度不足 32 字节（AIDA_JWT_SECRET）");
        }
        if (!StringUtils.hasText(props.getAgent().getBaseUrl())) {
            problems.add("aida.agent.base-url 缺失（AIDA_AGENT_BASE_URL）");
        }
        if (!StringUtils.hasText(props.getAgent().getInternalToken())
                || props.getAgent().getInternalToken().length() < 32) {
            problems.add("aida.agent.internal-token 缺失或长度不足 32 字符（AIDA_INTERNAL_TOKEN）");
        }
        String hash = props.getAuth().getSingleUser().getPasswordHash();
        if (!StringUtils.hasText(props.getAuth().getSingleUser().getUsername())) {
            problems.add("aida.auth.single-user.username 缺失（AIDA_ADMIN_USERNAME）");
        }
        boolean desktop = environment.matchesProfiles("desktop");
        if (!StringUtils.hasText(hash) || !hash.startsWith("$2")) {
            if (desktop) {
                // 桌面版：留空是正常状态，首次启动由界面创建管理员（SetupService）
                log.info("未配置管理员密码摘要：首次启动将由界面创建管理员账号");
            } else {
                problems.add("aida.auth.single-user.password-hash 必须是 BCrypt 摘要（AIDA_ADMIN_PASSWORD_HASH）");
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("配置校验失败（" + ErrorCode.CONFIG_INVALID.code() + "）：\n - "
                    + String.join("\n - ", problems));
        }

        log.info("配置校验通过：version={}, profile={}, echoPermitAll={}, infraProbe={}",
                props.getVersion(), System.getProperty("spring.profiles.active", "default"),
                props.getSecurity().isEchoPermitAll(), props.getInfra().getProbe().isEnabled());
        if (props.getSecurity().isEchoPermitAll()) {
            log.warn("aida.security.echo-permit-all=true：/api/v1/echo/** 当前免鉴权，仅限 M0 骨架，M1 必须关闭");
        }

        // 账号分离的可观测证据（ADR-0002）：迁移账号与应用账号必须不同
        String appUser = environment.getProperty("spring.datasource.username", "<unset>");
        String flywayUser = environment.getProperty("spring.flyway.user", appUser);
        log.info("数据库账号：迁移(Flyway)={}，应用(Datasource)={}", flywayUser, appUser);
        if (flywayUser.equals(appUser)) {
            log.warn("迁移账号与应用账号相同：应用账号将拥有 DDL 权限，生产环境请配置 AIDA_DB_MIGRATOR_*");
        }
    }
}
