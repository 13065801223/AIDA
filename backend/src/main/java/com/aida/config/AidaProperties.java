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
    private Knowledge knowledge = new Knowledge();
    private Upload upload = new Upload();
    private Chat chat = new Chat();
    private Vision vision = new Vision();
    private Channel channel = new Channel();
    private License license = new License();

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
        /** 知识库内部接口前缀（M3：ingest / search / forget）。 */
        private String kbPath = "/internal/v1/kb";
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
        /**
         * 取消信号存储：{@code redis}（dev/server）/ {@code memory}（desktop）。
         * 见 CancelSignal 的两种实现。
         */
        private String cancelStore = "redis";
    }

    @Data
    public static class Auth {
        /**
         * 身份模式：{@code config}（桌面版默认，账号来自配置，单用户）
         * / {@code db}（server，多账号 + 角色权限）。
         */
        private String mode = "config";

        private SingleUser singleUser = new SingleUser();

        /** "记住此设备"：显式登录一次后，本机凭硬件指纹免密登录。 */
        private Remember remember = new Remember();

        @Data
        public static class SingleUser {
            private String username;
            /** 只存 BCrypt 摘要，禁止明文。留空 = 首次启动由界面创建管理员。 */
            private String passwordHash;
            private String displayName = "AIDA Admin";
            private String role = "ADMIN";
        }

        @Data
        public static class Remember {
            /** desktop 默认开；dev/server 默认关（服务器不该把免登录凭据写在磁盘上）。 */
            private boolean enabled = false;
            /** 有效期（天）。退出登录、改密、换机都会让凭据失效。 */
            private int ttlDays = 180;
        }
    }

    /**
     * License（M5-P6，默认关闭）。
     *
     * <p>关闭时 {@code NoopLicenseService} 恒为"已授权"，不产生任何限制；
     * 打开后未激活/指纹不符/过期都进只读模式，写接口返回 70001。</p>
     */
    @Data
    public static class License {
        /** 总开关：false 时完全不校验（默认，个人版与开发环境）。 */
        private boolean enabled = false;
        /** 未授权时是否真的拦截写操作（false 只提示、不拦截，便于灰度）。 */
        private boolean enforced = false;
        /** Ed25519 公钥（Base64，32 字节）。启用时必须配置。 */
        private String publicKey = "";
        /** 授权文件路径；留空 = {data-dir}/license/license.key。 */
        private String file = "";
        /** 签发方标识，写进状态便于排障。 */
        private String issuer = "AIDA";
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

    /**
     * 知识库与长期记忆（M3）。
     *
     * <p>切片参数、批量大小、检索条数全部配置化：这些值直接决定召回质量与
     * embedding 费用，调参不应该改代码。</p>
     */
    @Data
    public static class Knowledge {
        /** 文档流水线与检索总开关；关闭后上传仍可用，但不会解析/向量化。 */
        private boolean enabled = true;
        /** 单切片 token 数（SPEC §12.2：800）。 */
        private int chunkTokens = 800;
        /** 相邻切片重叠 token 数（SPEC §12.2：100）。 */
        private int chunkOverlap = 100;
        /**
         * 一次 embedding 请求最多多少条切片。
         *
         * <p>SPEC §12.2 按 OpenAI 官方端点（上限 2048）写的是 64，但国内常见兼容端点
         * 限制更严（通义 text-embedding-v3 单次 ≤10），64 会在文档稍大时直接 400。
         * 默认取 10，提速时可调到端点允许的上限。</p>
         */
        private int embedBatch = 10;
        /** embedding 失败重试次数（SPEC §12.2：3）。 */
        private int embedRetry = 3;
        /** 向量维度：必须与 embedding 模型一致，切换模型要同步改。 */
        private int dim = 1024;
        /** 知识库集合前缀，最终集合名 aida_kb_{model}_{dim}。 */
        private String collectionPrefix = "aida_kb";
        /** 记忆集合前缀，最终集合名 aida_memory_{dim}。 */
        private String memoryCollection = "aida_memory";
        /** 向量召回的候选条数（重排前）。 */
        private int searchTopK = 20;
        /** 进入上下文的条数。 */
        private int searchTopN = 5;
        /**
         * 向量相似度下限。取 0.12 而不是 0.2：短切片与长切片的余弦分布差别很大，
         * 阈值定高会把"确实相关但只有两三句匹配"的片段静默丢掉。
         */
        private double minScore = 0.12;
        /** 记忆召回条数。 */
        private int memoryTopN = 5;
        /** 记忆相似度下限：比知识库更宽松——少召回一条记忆比"想不起用户是谁"更糟。 */
        private double memoryMinScore = 0.12;
        /** 相似度高于此值视为重复记忆（SPEC：0.92）。 */
        private double memoryDupThreshold = 0.92;
        /** 一轮最多沉淀几条记忆（SPEC：0~3）。 */
        private int memoryMaxCandidates = 3;
        /** 单用户记忆上限，超出按"命中少 + 最久未用"淘汰。 */
        private int maxMemoryPerUser = 500;
        /** 单次解析+向量化的超时（秒）；500MB PDF 可能跑十几分钟。 */
        private int ingestTimeoutSec = 1800;
        /** 解析用的临时文件目录；留空 = ${aida.data-dir}/tmp/kb。 */
        private String tempDir;
        /** 数据库里没有 purpose=embedding 的模型时，用这组兜底配置。 */
        private Embedding embedding = new Embedding();
    }

    /** 兜底 embedding 配置（数据库配置优先，见 ModelProviderService#resolveForEmbedding）。 */
    @Data
    public static class Embedding {
        private String baseUrl;
        private String apiKey;
        private String model;
    }

    /**
     * 上传（SPEC §12.1）：mode=minio 走对象存储分片直传；mode=local 走本地盘，
     * 接口形状完全一致，前端不需要知道后端是哪种存储。
     */
    @Data
    public static class Upload {
        /** minio / local。 */
        private String mode = "minio";
        /** 单文件上限（字节）。 */
        private long maxSizeBytes = 2L * 1024 * 1024 * 1024;
        /** 分片大小（字节）：S3 分片除最后一片外不得小于 5MB。 */
        private int partSizeBytes = 8 * 1024 * 1024;
        /** 允许的扩展名（逗号分隔，小写）。 */
        private String allowTypes = "pdf,docx,xlsx,png,jpg,md,txt,zip";
        /**
         * 聊天附件白名单（M3.5）：与知识库分开。
         *
         * <p>合成一个列表会让两件事互相绑架——知识库要的是"能解析成文本"，
         * 聊天要的是"模型能看懂"。图片进知识库只会必然失败，反之亦然。</p>
         */
        private String chatAllowTypes = "png,jpg,jpeg,webp,pdf,docx,xlsx";
        /** 预签名有效期（秒）。 */
        private int presignTtlSec = 900;
        /** 分片数上限，防前端拆成上万个碎片。 */
        private int maxParts = 2048;
        /** MinIO / S3 兼容端点与凭证；mode=local 时不使用。 */
        private Minio minio = new Minio();

        @Data
        public static class Minio {
            private String endpoint;
            private String accessKey;
            private String secretKey;
            private String bucket = "aida-files";
            private String region = "us-east-1";
        }
    }

    /**
     * 聊天附件（M3.5）：条数与单文件上限。
     *
     * <p>图片 10MB / 文档 20MB 是服务端硬上限；前端在校验之前会先压缩图片
     * （最长边 2048、质量 80、目标 ≤1.5MB），所以正常路径远达不到这个数。</p>
     */
    @Data
    public static class Chat {
        /** 一条消息最多几个附件。 */
        private int maxAttachments = 4;
        /** 单张图片上限（字节）。 */
        private long imageMaxBytes = 10L * 1024 * 1024;
        /** 单个文档上限（字节）。 */
        private long documentMaxBytes = 20L * 1024 * 1024;
    }

    /**
     * 图片能力探测（M3.5）。
     *
     * <p>"没探测过"不能当成"不支持"——用户换了多模态模型却还用不了图，
     * 是最难自己想明白的一类问题。所以默认打开自动探测：打开聊天页时顺手测一次。</p>
     */
    @Data
    public static class Vision {
        /** 打开聊天页时若能力未知，自动探测一次（12 token 级别的小请求）。 */
        private boolean autoProbe = true;
        /** 单次探测超时（秒）：太短会误判慢模型，太长会拖慢首屏。 */
        private int probeTimeoutSec = 6;
        /** 探测失败后的冷却（秒）：端点不通时不要每次打开页面都白等。 */
        private int failureCooldownSec = 600;
    }

    /**
     * IM 远程入口（M4）。
     *
     * <p>{@code enabled=false} 时 {@code /internal/v1/im/**} 一律返回"未启用"，
     * 不影响 Web 端任何功能——OpenClaw 是可选的 sidecar，连不上也不能让主流程崩。</p>
     */
    @Data
    public static class Channel {
        /** 总开关：默认关闭，由 .env 的 AIDA_CHANNEL_ENABLED 打开。 */
        private boolean enabled = false;
        /** 每个 peer 每分钟最多几条指令。 */
        private int rateLimitPerMinute = 30;
        /** 长文本分段长度（微信单条上限约 2048，留余量）。 */
        private int outboundChunkSize = 2000;
        /** 单条入站消息最大字符数，超出直接截断并提示。 */
        private int inboundMaxChars = 8000;
        /** 渠道展示名，前端渠道页用。 */
        private String displayName = "微信 / QQ";
        /** OpenClaw Gateway 地址：仅用于前端展示连接状态，连不上不影响任何功能。 */
        private String gatewayUrl = "http://127.0.0.1:18789";
        /** 探测 Gateway 的超时（毫秒）：必须短，渠道页不能因为 sidecar 没起来而卡住。 */
        private int gatewayProbeTimeoutMs = 800;
        /** 安装目录（由桌面启动器传入）：OpenClaw 接入脚本写在这里，不依赖开发机路径。 */
        private String installDir = "";
        /** OpenClaw state 目录：留空则用 OPENCLAW_STATE_DIR 或 ~/.openclaw。 */
        private String openclawStateDir = "";
        /** Gateway 启动脚本：留空则用 <state>/run-gateway.cmd；也允许用户在页面指定。 */
        private String openclawGatewayCmd = "";
    }
}
