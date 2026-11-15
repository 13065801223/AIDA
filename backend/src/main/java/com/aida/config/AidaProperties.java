package com.aida.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * aida.* 全部配置项的强类型映射。
 *
 * <p>源码里不出现任何地址、端口、密钥默认值；一切来自环境变量或 .env（SPEC §10）。</p>
 */
@Data
@ConfigurationProperties(prefix = "aida")
public class AidaProperties {

    /** 对外声明的版本号，/system/health 与 /system/config 都会下发。 */
    private String version = "0.1.0-m0";

    /** 前端默认请求超时，随 /system/config 下发。 */
    private long requestTimeoutMs = 30_000L;

    /** 功能开关全部走配置，不在代码里写死。 */
    private Map<String, Boolean> features = new LinkedHashMap<>();

    private Agent agent = new Agent();
    private Security security = new Security();
    private Auth auth = new Auth();
    private Echo echo = new Echo();
    private Infra infra = new Infra();
    private Retention retention = new Retention();

    @Data
    public static class Agent {
        /** Python Agent 内部地址。 */
        private String baseUrl;
        /** 内部凭证，backend → agent 唯一信任来源。 */
        private String internalToken;
        /** 内部 SSE 回显路径。 */
        private String echoPath = "/internal/v1/echo/stream";
        /** agent 健康检查路径。 */
        private String healthPath = "/health";
        /** 单次 run 的最长等待时间。 */
        private int timeoutSec = 120;
    }

    @Data
    public static class Security {
        /** JWT HS256 密钥，长度必须 >= 32 字节。 */
        private String jwtSecret;
        private Duration accessTtl = Duration.ofMinutes(15);
        private String issuer = "aida";
        /** 前端独立端口时的跨域白名单，逗号分隔；留空表示不开跨域。 */
        private String corsAllowedOrigins;
        /** M0 临时放开 echo 两个接口，M1 接会话后必须置 false。 */
        private boolean echoPermitAll = true;
    }

    @Data
    public static class Auth {
        private SingleUser singleUser = new SingleUser();

        @Data
        public static class SingleUser {
            private String username;
            /** 只存 BCrypt 摘要，禁止明文。 */
            private String passwordHash;
            private String displayName = "AIDA Admin";
            private String role = "ADMIN";
        }
    }

    @Data
    public static class Echo {
        /** 逐字输出的字符间隔。 */
        private long charDelayMs = 100L;
        /** 空闲心跳间隔，防代理超时。 */
        private long heartbeatSec = 15L;
        /** 单条 SSE 连接的最长时间。 */
        private long streamTimeoutMs = 600_000L;
        /** 回显文本。 */
        private String text = "pong";
    }

    @Data
    public static class Infra {
        private Probe probe = new Probe();

        @Data
        public static class Probe {
            private boolean enabled = true;
            private String qdrantUrl;
            private String qdrantApiKey;
            private String minioUrl;
            private int timeoutMs = 2000;
        }
    }

    /**
     * 数据保留策略。run_event 是唯一允许物理清理的表（ADR-0002）。
     */
    @Data
    public static class Retention {
        /** 事件保留天数，<= 0 表示不清理。 */
        private int runEventDays = 30;
        /** 清理任务 cron，默认每天 03:30。 */
        private String runEventCleanupCron = "0 30 3 * * *";
    }
}
