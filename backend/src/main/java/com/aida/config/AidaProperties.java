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
    private String version = "0.3.0-m2";

    /** 前端默认请求超时，随 /system/config 下发。 */
    private long requestTimeoutMs = 30_000L;

    /** 本地数据目录（密钥文件、会话转录、桌面版 SQLite 都落这里）。 */
    private String dataDir;

    /** 功能开关全部走配置，不在代码里写死。 */
    private Map<String, Boolean> features = new LinkedHashMap<>();

    private Agent agent = new Agent();
    private Security security = new Security();
    private Auth auth = new Auth();
    private Echo echo = new Echo();
    private Infra infra = new Infra();
    private Retention retention = new Retention();
    private Approval approval = new Approval();
    private Run run = new Run();
    private TaskBusConfig taskbus = new TaskBusConfig();
    private Schedule schedule = new Schedule();
    private Bg bg = new Bg();
    private Todo todo = new Todo();

    @Data
    public static class Agent {
        /** Python Agent 内部地址。 */
        private String baseUrl;
        /** 内部凭证，backend → agent 唯一信任来源。 */
        private String internalToken;
        /** 内部 SSE 回显路径。 */
        private String echoPath = "/internal/v1/echo/stream";
        /** 内部 run 入口前缀（resume/cancel 在其后拼接）。 */
        private String runPath = "/internal/v1/runs";
        /** agent 健康检查路径。 */
        private String healthPath = "/health";
        /** 后台任务列表/输出路径（M2）。 */
        private String bgTasksPath = "/internal/v1/bg-tasks";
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
        /** M0 临时放开 echo 两个接口；M1 起由 chat 路由承担，保持开关只为兼容。 */
        private boolean echoPermitAll = true;
        /** 模型 API Key 的加密主密钥（base64 / hex / 任意口令派生），服务器部署用。 */
        private String masterKey;
        /** 主密钥文件路径；为空时用 {@code ${aida.data-dir}/master.key}。 */
        private String masterKeyFile;
    }

    @Data
    public static class Approval {
        /** 审批单有效期（秒），与 agent 侧 AIDA_AGENT_APPROVAL_TTL_SEC 必须一致。 */
        private int ttlSec = 120;
    }

    @Data
    public static class Run {
        /** 单轮步数上限，同时决定 agent 的 recursion_limit = maxSteps * 3。 */
        private int maxSteps = 30;
        /** 单轮超时（秒）。 */
        private int timeoutSec = 600;
        /** 单轮 token 上限（输入+输出累计），随 limits 下发给 agent。 */
        private int maxTokens = 32_768;
        /** 心跳间隔（毫秒）：后端每隔这么久给活跃 run 续一次心跳。 */
        private long heartbeatMs = 15_000L;
        /** 判定为僵死 run 的心跳超时（秒）。 */
        private int staleSec = 90;
        /** 单条会话同时只允许一个 run（任务卡 §验收 5）。 */
        private boolean sessionLockEnabled = true;
        /** run_event 合并写入窗口（毫秒）。 */
        private long eventFlushMs = 200;
        /** 取消信号 key 前缀，必须与 agent 的 AIDA_AGENT_CANCEL_KEY_PREFIX 一致。 */
        private String cancelKeyPrefix = "aida:cancel";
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

    /**
     * TaskBus 配置（SPEC §2.2）：实现由配置选，业务代码只依赖接口。
     */
    @Data
    public static class TaskBusConfig {
        /** redis（dev）/ inprocess（desktop、单测）/ rabbitmq（server，M4 接入）。 */
        private String type = "redis";
        /** 队列 key 前缀，与其它 Redis 数据隔离。 */
        private String keyPrefix = "aida:bus";
        /** 一次最多领取多少条。 */
        private int batchSize = 10;
        /** 后台 worker 轮询间隔（毫秒）。 */
        private long pollMs = 1000;
        /** 失败重试上限，达到即进死信。 */
        private int maxAttempts = 3;
        /** 重试退避基数（秒）：第 n 次重试延后 n * backoffSec。 */
        private int backoffSec = 5;
        /** PROCESSING 超过这个秒数视为进程崩溃留下的孤儿，可被重新领取。 */
        private int leaseSec = 120;
    }

    /**
     * 定时任务：扫描周期只影响"到点误差"，不参与 cron 计算。
     */
    @Data
    public static class Schedule {
        /** 扫描间隔（毫秒）。越大越省 CPU，但到点触发越迟。 */
        private long scanMs = 15_000L;
        /** 单次扫描最多触发多少个任务（防雪崩）。 */
        private int batchSize = 5;
        /** 定时任务默认入口标识，写进 agent_run.entry 与审批单。 */
        private String entry = "SCHEDULE";
    }

    /**
     * 后台任务：后端只保存状态，真正的进程在 agent 侧。
     */
    @Data
    public static class Bg {
        /** 心跳超过这个秒数且仍是 RUNNING 的行，重启时标 INTERRUPTED。 */
        private int staleSec = 180;
        /** 列表接口默认返回条数。 */
        private int listLimit = 50;
    }

    /**
     * 会话内任务清单：限制条目数，避免模型刷出几百条把面板撑爆。
     */
    @Data
    public static class Todo {
        private int maxItems = 60;
        private int listLimit = 200;
    }
}
