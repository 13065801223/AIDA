"""运行期配置：全部来自环境变量 / .env，代码里不写任何地址、端口、密钥。

环境变量前缀 ``AIDA_AGENT_``，读取顺序：
1. 真实环境变量
2. 仓库根 ``.env``（开发时从 agent/ 启动，路径 ../.env）
3. ``agent/.env``（可选，本地覆盖）

Redis 连接参数刻意复用后端那套 ``AIDA_REDIS_*``（见 ``redis_*`` 字段的
``validation_alias``）：checkpoint 与后端共用同一个实例，不让运维维护两份口令。
"""

from __future__ import annotations

from pydantic import AliasChoices, Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_prefix="AIDA_AGENT_",
        env_file=("../.env", ".env"),
        env_file_encoding="utf-8",
        extra="ignore",
    )

    app_name: str = "aida-agent"
    version: str = "1.0.0"

    # 监听地址与端口：必须由 AIDA_AGENT_HOST / AIDA_AGENT_PORT 下发。
    # 这是唯一对外暴露面（且必须是回环），所以不提供代码内默认值，缺配置直接拒绝启动。
    host: str = ""
    port: int = 8000

    # backend -> agent 的内部凭证，长度 >= 32，两端必须一致。
    internal_token: str = ""

    log_level: str = "INFO"

    # ---------------------------------------------------------------- M0 回显
    # 回显节奏：每字符间隔（毫秒）
    echo_char_delay_ms: int = 100
    # 回显文本（M0 固定 pong，用于验证链路）
    echo_text: str = "pong"

    # ---------------------------------------------------------------- 运行限制
    # 单轮最多多少步（一次 LLM 调用算 1 步），recursion_limit = max_steps * 3
    max_steps: int = 30
    # 单轮最长墙钟时间
    run_timeout_sec: int = 600
    # 单轮 token 上限（输入+输出累计）；<=0 表示不设上限。
    # 后端每次 run 也会通过 limits.maxTokens 下发，这里只是脱离后端时的兜底。
    max_tokens: int = 0
    # 取消信号：backend 写 Redis key，agent 在每个节点入口检查一次（M2 §6）
    cancel_key_prefix: str = "aida:cancel"
    cancel_check_enabled: bool = True
    # redis（dev/server，跨进程）| memory（desktop，无 Redis 时进程内标记）。
    # 桌面版后端与 agent 同机，取消的"立即生效"由内部 HTTP 的 task.cancel() 保证，
    # memory 只是让"标记—边界检查"这条链路在两种部署下语义一致。
    cancel_backend: str = "redis"

    # ---------------------------------------------------------------- 工具
    # 相对路径的基准目录；留空 = 当前用户主目录。
    # 不是"环境硬编码"：给桌面版安装器与单测一个可注入的根，避免测试写到真实主目录。
    workspace_root: str = ""
    # bash 超时（秒），超时杀进程树
    bash_timeout_sec: int = 120
    # 回给模型的单条工具结果上限（字符）
    model_preview_chars: int = 8000
    # 超过该字符数的工具结果先落盘，只回预览（压缩第一层）
    persist_threshold: int = 20000
    # 单文件读取上限（字节），超限提示用 offset/limit 分段
    max_read_bytes: int = 2_000_000

    # ---------------------------------------------------------------- 后台任务
    # 前台 bash 超过这个秒数就转后台，返回 bg 任务号让模型用 bash_output 拉取。
    # 0 表示关闭自动转后台（只能显式 run_in_background=true）。
    auto_background_sec: int = 30
    # 同时运行的后台任务上限，超过拒绝新任务（避免把用户机器塞满）
    bg_max_running: int = 8
    # bash_output 单次回给模型的最大字符数
    bg_output_chars: int = 8000

    # ---------------------------------------------------------------- 任务清单
    # 会话内 todo 最多条目数；超过截断并提示模型精简
    todo_max_items: int = 30

    # ---------------------------------------------------------------- 浏览器
    browser_enabled: bool = True
    # 默认无头；需要看过程可在 .env 里开
    browser_headless: bool = True
    # 浏览器通道：留空 = 用 Playwright 自带的 Chromium（首次使用需下载）；
    # 填 chrome / msedge / chromium = 直接用系统已装的浏览器（离线/内网机器用这个）
    browser_channel: str = ""
    # 用户数据目录（登录态落这里，绝不把 cookie 写进 DB）；留空= data_dir/browser
    browser_profile_dir: str = ""
    # 单次操作（导航/点击/取文本）超时（秒）
    browser_timeout_sec: int = 30
    # extract 返回给模型的最大字符数
    browser_extract_chars: int = 6000

    # ---------------------------------------------------------------- 上下文压缩
    # 模型窗口（token），配置化而非按模型写死
    context_window_tokens: int = 65536
    # 触发压缩的占用比例
    compact_threshold: float = 0.7
    # 微压缩保留最近 N 条工具结果不动
    keep_recent_tool_results: int = 2
    # 归档/落盘目录（相对 AIDA_AGENT_DATA_DIR）
    data_dir: str = ".aida-agent"

    # ---------------------------------------------------------------- 聊天附件（M3.5）
    # 附件由 backend 上传、agent 通过内部流式接口现取（字节不经过 Java 堆）。
    # 这里的上限与 backend 的 aida.chat.* 保持一致：两边都校验，任何一边被绕过都不致命。
    attachment_image_max_bytes: int = 10 * 1024 * 1024
    attachment_document_max_bytes: int = 20 * 1024 * 1024
    # 单次下载超时（秒）
    attachment_fetch_timeout_sec: int = 120
    # PDF 只读前 N 页；DOCX/PDF 正文总字符上限
    attachment_pdf_max_pages: int = 20
    attachment_max_chars: int = 8000
    # XLSX 只读前 N 行 / N 列（保留表头）
    attachment_xlsx_max_rows: int = 200
    attachment_xlsx_max_cols: int = 30
    # 解压前限制（docx/xlsx 都是 zip）：条目数与解压后总大小
    attachment_zip_max_entries: int = 2000
    attachment_zip_max_bytes: int = 200 * 1024 * 1024
    # 一张图按多少 token 估算（压缩后仍远大于文字，估低了会直接撞上下文上限）
    attachment_image_tokens: int = 1200
    # 附件临时目录；留空 = <data_dir>/tmp/attachments
    attachment_temp_dir: str = ""

    # ---------------------------------------------------------------- 审批
    # 审批单有效期（秒），与 Java 侧的 aida.approval.ttl-sec 必须一致
    approval_ttl_sec: int = 120

    # ---------------------------------------------------------------- 后端回调
    # Java 侧内部地址（决策、审计的权威方）。默认留空：正常运行由 backend 在
    # 每次 run 请求里用 X-AIDA-Callback-Base 头下发，agent 只接受回环地址；
    # 只有脱离 backend 单独调试时才需要在环境里显式配一个。
    backend_base_url: str = ""
    # agent -> backend 的内部凭证，缺省复用 internal_token
    backend_internal_token: str = ""
    # 工具判定请求路径
    decision_path: str = "/internal/v1/tool-decisions"
    # 判定请求超时（秒），超时按 DENY 处理（fail-closed）
    decision_timeout_sec: int = 10

    # ---------------------------------------------------------------- Skill（M5-P2）
    # skills/<name>/SKILL.md 的根目录；留空 = <data_dir>/skills
    # 目录（name + description）进系统提示，全文由 load_skill 工具按需加载。
    skills_dir: str = ""
    # 单个 SKILL.md 全文上限（字符）；超过截断并告知模型
    skill_max_chars: int = 6000
    # 目录最多注入多少个技能（防止有人放了 200 个 skill 把提示词撑爆）
    skill_max_items: int = 40

    # ---------------------------------------------------------------- MCP（M5-P2）
    # 总开关：关掉后不读配置、不拉进程、不注入外部工具
    mcp_enabled: bool = True
    # 配置路径；留空 = <data_dir>/mcp.json
    mcp_config_path: str = ""
    # 一次 run 开始前等待 MCP 就绪的上限（秒）；超时按"少几个工具"继续
    mcp_ready_timeout_sec: int = 25
    # 单次 tools/call 超时（秒）：超时即杀进程，下次调用重拉
    mcp_call_timeout_sec: int = 60
    # 进程启动 + 握手超时（秒）：首次 npx 下载包可能很慢，给宽一点
    mcp_start_timeout_sec: int = 90
    # 空闲这么久之后 ping 一次确认还活着（秒）
    mcp_heartbeat_sec: int = 45
    # 连续启动失败多少次后暂停自动重试
    mcp_max_restarts: int = 5
    # 重试退避基数（秒）：第 n 次失败等 base * 2^(n-1)，上限 30s
    mcp_restart_backoff_sec: float = 2.0
    # 空闲多久回收连接（秒）；0 = 不回收。远程连接与 node 进程都不该常驻
    mcp_idle_shutdown_sec: int = 900

    # ---------------------------------------------------------------- 沙箱（M5-P4）
    # off = 与 M1–M4 完全一致（裸跑）；light = Job Object + 受限令牌 + 环境/目录圈禁。
    # 桌面版默认开 light：一条命令把内存吃光时，AIDA 主进程必须还活着。
    sandbox_mode: str = "light"
    # 沙箱不可用（创建作业/进程失败）时是否拒绝执行。true=拒绝（安全方向），
    # false=降级裸跑（只在明确知道环境不支持时开）。
    sandbox_fail_closed: bool = True
    # 父进程退出时连带杀掉作业内所有进程（避免 AIDA 崩了留下一堆孤儿 cmd）
    sandbox_kill_on_close: bool = True
    # bash 单条命令的内存上限（MB）与 CPU 时间预算（秒）。CPU 预算按累计 CPU 时间算，
    # 不是墙钟时间：编译类任务可以慢慢跑，但不能拿满多核一直烧。
    sandbox_bash_memory_mb: int = 2048
    # 看门狗动手的阈值 = 预算 × 该比例。作业上限只让分配失败，进程往往在
    # 碰到 100% 之前就死于 MemoryError；提前一点杀才能稳定地"终止并说明原因"。
    sandbox_memory_kill_ratio: float = 0.9
    sandbox_bash_cpu_seconds: float = 600
    # 作业 CPU 速率硬上限（百分比，0=不限制）。它会"限速"而不是"杀死"，
    # 用来防止单条命令把机器拖到无法交互。
    sandbox_cpu_rate_pct: int = 80
    sandbox_max_processes: int = 16
    # MCP 服务是常驻进程，只限内存与进程数（CPU 预算对常驻进程没有意义）
    sandbox_mcp_memory_mb: int = 2048
    sandbox_mcp_max_processes: int = 8
    # MCP 默认不降权：它由部署者配置、且需要写 node 缓存；作业与内存上限仍然生效
    sandbox_mcp_drop_privileges: bool = False
    # bash 是否降权（CreateRestrictedToken + CreateProcessAsUser；失败自动回退继承令牌）
    sandbox_drop_privileges: bool = True
    # 沙箱目录（临时文件/工作目录）；留空 = <data_dir>/sandbox
    sandbox_root: str = ""
    # 允许作为工作目录的根（逗号分隔）；留空 = 主目录 + workspace_root + 沙箱目录
    sandbox_allowed_roots: str = ""
    # 看门狗轮询间隔（毫秒）：内存/CPU 越限的判定精度
    sandbox_watch_interval_ms: int = 250

    # ---------------------------------------------------------------- Checkpointer
    # redis（dev/server）| sqlite（desktop）| memory（单测）
    checkpoint_backend: str = "redis"
    checkpoint_prefix: str = "aida:ckpt"
    # 单测/桌面版用；为空时 deri于 data_dir
    checkpoint_sqlite_path: str = ""
    # checkpoint 保留时长（秒），0 表示不设 TTL
    checkpoint_ttl_sec: int = 604800

    # Redis 连接：与后端共用 AIDA_REDIS_*，也允许 AIDA_AGENT_REDIS_* 覆盖
    redis_host: str = Field(default="", validation_alias=AliasChoices("AIDA_AGENT_REDIS_HOST", "AIDA_REDIS_HOST"))
    redis_port: int = Field(default=6379, validation_alias=AliasChoices("AIDA_AGENT_REDIS_PORT", "AIDA_REDIS_PORT"))
    redis_password: str = Field(default="", validation_alias=AliasChoices("AIDA_AGENT_REDIS_PASSWORD", "AIDA_REDIS_PASSWORD"))
    redis_db: int = 0

    # ---------------------------------------------------------------- 模型兜底
    # 正常由 backend 每次 run 下发（model_provider 表）；这组只给 scripts/ 下的
    # 联通性自测脚本用，缺省为空 = 不允许在无下发的情况下跑真实模型。
    llm_base_url: str = ""
    llm_api_key: str = ""
    llm_model: str = ""
    llm_temperature: float = 0.3
    llm_max_tokens: int = 0
    # 单次 LLM 请求超时（秒）
    llm_timeout_sec: int = 120
    # 流式调用是否要求返回 usage（maxTokens 预算与 token 记账都依赖它）。
    # 个别 OpenAI 兼容网关不认 stream_options，遇到 400 时把它关掉。
    llm_stream_usage: bool = True

    # ---------------------------------------------------------------- 知识库（M3）
    # 向量库形态：server（dev，连 Qdrant 容器）| local（desktop，进程内嵌目录）
    qdrant_mode: str = "server"
    # 与后端共用 AIDA_QDRANT_URL / AIDA_QDRANT_API_KEY，也允许 AIDA_AGENT_QDRANT_* 覆盖
    qdrant_url: str = Field(default="", validation_alias=AliasChoices("AIDA_AGENT_QDRANT_URL", "AIDA_QDRANT_URL"))
    qdrant_api_key: str = Field(default="", validation_alias=AliasChoices("AIDA_AGENT_QDRANT_API_KEY", "AIDA_QDRANT_API_KEY"))
    # local 模式的存储目录；留空 = <data_dir>/qdrant
    qdrant_local_path: str = ""
    # 总开关：关掉后不检索、不写记忆（上传仍可解析，只是不进上下文）
    kb_enabled: bool = True
    # 切片与 embedding 的默认值（后端每次请求也会下发，这里只给脱离后端的自测兜底）
    kb_chunk_tokens: int = 800
    kb_chunk_overlap: int = 100
    kb_embed_batch: int = 10
    kb_embed_retry: int = 3
    kb_dim: int = 1024
    # 检索：候选 20 → 重排 → 取 5；min_score 用来挡掉"完全不相干"的片段
    kb_top_k: int = 20
    kb_top_n: int = 5
    kb_min_score: float = 0.12
    # 记忆：召回 5 条；相似度 >0.92 视为重复
    kb_memory_top_n: int = 5
    kb_memory_min_score: float = 0.12
    # 回传超时（秒）：切片正文回传失败会让整份文档重试，所以给得比普通请求宽
    kb_notify_timeout_sec: int = 60
    # tree-sitter 语法缓存目录；留空 = <data_dir>/tree-sitter
    tree_sitter_cache_dir: str = ""

    @property
    def backend_token(self) -> str:
        return self.backend_internal_token or self.internal_token


settings = Settings()
