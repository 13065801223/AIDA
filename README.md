# AIDA

**跑在你自己电脑上的个人 AI Agent 平台。**

不是把聊天框套在模型外面 —— 它真的动手，但每次动手前都会先问你。

![Java](https://img.shields.io/badge/Java-21-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.6-brightgreen)
![Python](https://img.shields.io/badge/Python-3.11-blue)
![Vue](https://img.shields.io/badge/Vue-3.5-42b883)
![Platform](https://img.shields.io/badge/Platform-Windows-lightgrey)
![License](https://img.shields.io/badge/License-MIT-yellow)

---

## 这是什么

AIDA 是一个**单机个人 AI Agent**：装在你自己的 Windows 上，用你自己的模型 API Key，操作你自己的电脑。

和"网页版 AI 助手"的四点不同：

- **有一双手** —— 读写文件、执行命令、开关软件、读写剪贴板、驱动浏览器，不是只会输出文字
- **有刹车** —— 危险操作必须你点同意，拒绝就真的不执行；判定权在后端，模型绕不过去
- **记得你** —— 本地知识库 + 向量记忆，资料不出本机
- **能被远程使唤** —— 微信 / QQ 发条消息，它在你电脑上干活

## 能做什么

| 阶段 | 能力 |
|---|---|
| **M1 会操作电脑** | 11 个内置工具（读/写/改文件、glob、列目录、bash、剪贴板读写、开关应用、系统信息）；三级权限（allow / confirm / deny）；审批真挂起（LangGraph `interrupt()` + checkpoint），刷新页面仍能看到待审批并继续 |
| **M2 会做复杂任务** | 多步规划、任务看板、5 段 cron 定时任务、token 预算与超时、随时取消；任务状态落库，杀进程重启后能标 `INTERRUPTED` 并重试；浏览器操作 |
| **M3 认识你的资料** | 知识库：上传 → 解析 → 切片（800 token / 100 重叠）→ 向量化 → Qdrant 检索；长期记忆的写入、召回、pin 与压缩事件回溯 |
| **M3.5 聊天附件** | 图片、PDF、Office 文档直接丢进对话；历史消息里的图片自动降级为占位符，不重复烧 token |
| **M4 IM 远程指挥** | 微信 / QQ 通过 OpenClaw（ACP 协议）接入，手机发消息，电脑上真执行；会话白名单、单条消息审计 |
| **M5 可交付** | 多用户 RBAC（20 个权限点，跨用户一律 403）、Windows 沙箱（Job Object + 看门狗 + 受限令牌 + 环境脱敏）、MCP 服务库与技能库（密钥加密入库）、Ed25519 授权（失效只读降级）、免 JDK/Python/Docker 的桌面安装包 |

## 架构

三进程 + 中间件，职责严格分离：

```
┌────────────────┐   SSE / REST   ┌─────────────────┐     HTTP     ┌──────────────────┐
│   Vue 3 前端    │ ─────────────► │   Spring Boot   │ ───────────► │   Python Agent   │
│   :5173        │ ◄───────────── │   :8080         │ ◄─────────── │   :8000          │
│  聊天/看板/设置  │                │  鉴权·权限·编排   │              │  LangGraph 主循环 │
└────────────────┘                └────────┬────────┘              └────────┬─────────┘
                                           │                                │
                              MySQL · Redis · Qdrant · MinIO        工具 / 沙箱 / 技能
```

三条不可动摇的设计原则：

1. **判定权在 Java，不在模型。** 模型只能"请求"操作，能不能做由后端的权限引擎裁决（`allow` / `confirm` / `deny`）。即使提示词被注入，也绕不过服务端判定。
2. **双 Profile，同一份代码。** `dev` / `server` 走容器（MySQL 8.4 + Redis 7.4 + Qdrant Server + MinIO）；`desktop` 全本地（SQLite + 本地向量库 + 本地盘），**停掉全部容器仍能完整跑一轮工具调用**。
3. **只做 OpenAI 兼容。** 模型配置永远只有三个字段：`baseUrl` + `apiKey` + `model`。不绑定任何厂商，换模型 = 改三行配置。

## 技术栈

| 层 | 选型 |
|---|---|
| 前端 | Vue 3.5 · TypeScript 5.7 · Vite 5 · Element Plus 2.8 · Pinia |
| 后端 | Java 21 · Spring Boot 3.5.6 · MyBatis-Plus · Flyway（MySQL / SQLite 双方言） |
| Agent | Python 3.11 · FastAPI · LangGraph · 自研 Redis / SQLite checkpointer |
| 存储 | MySQL 8.4 / SQLite · Redis 7.4 · Qdrant v1.12.4 · MinIO |
| 桌面 | PyInstaller · jlink · Inno Setup · pystray · Edge `--app` |

## 快速开始

### 方式一：桌面版（只想用）

1. 运行 `AIDA-Setup-x.y.z.exe`，装完双击桌面图标
2. 首次启动会让你初始化管理员账号
3. 进「设置 → 模型」，填 `baseUrl` / `apiKey` / `model`（任何 OpenAI 兼容端点）
4. 想用知识库，再加一条 `purpose = embedding` 的模型配置

不需要 JDK、Python、Docker。数据在 `%LOCALAPPDATA%\AIDA`。

### 方式二：从源码跑（想改）

**前置**：JDK 21、Maven 3.9+、Node 18+、Python 3.11、Docker Desktop

```bash
# 1. 配置（两份：容器侧 + 应用侧，改密码时两边都要同步）
cp deploy/.env.example deploy/.env      # 改掉所有 CHANGE_ME
cp .env.example .env                    # 数据库账号密码与上面保持一致

# 2. 起中间件
docker compose -f deploy/docker-compose.infra.yml --env-file deploy/.env up -d

# 3. 起三端（三个独立窗口）
scripts\dev-start.cmd
```

| 服务 | 地址 | 就绪时间 |
|---|---|---|
| 前端 | http://127.0.0.1:5173 | ~5s |
| 后端 | http://127.0.0.1:8080 | ~50s |
| Agent | http://127.0.0.1:8000 | ~20s |

关闭窗口即停服务；`scripts\dev-stop.cmd` 按端口兜底清理。

> 只想跑桌面 profile（零容器）：
> ```bash
> desktop\.venv\Scripts\python.exe -m aida_desktop --dev
> ```

## 目录结构

```
backend/              Spring Boot：鉴权、权限判定、run 编排、SSE 网关
  src/main/java/com/aida/
    auth/ channel/ chat/ knowledge/ mcp/ model/ permission/ rbac/
    run/ schedule/ skill/ system/ task/ taskbus/ license/      ← 按功能分包
agent/                Python Agent：LangGraph 主循环
  aida_agent/
    graph/            prepare → agent → route → tools → token_guard → finalize
    kb/               切片、embedding、Qdrant 检索、记忆
    policy/ sandbox/  工具执行与沙箱
    acp_server.py     OpenClaw ACP 入口（--acp）
frontend/             Vue 3：聊天、任务看板、知识库、渠道、设置
desktop/              桌面壳：进程编排、单实例、托盘、自动更新
packaging/            打包脚本（jlink + PyInstaller + Inno Setup）
deploy/               docker-compose.infra.yml + MySQL 初始化 SQL
scripts/              三端启动脚本 + 全套 e2e 验收脚本
docs/                 规格书、里程碑计划、ADR、开发总结
```

## 配置

全部配置集中在根 `.env`（应用侧）与 `deploy/.env`（容器侧），模板见 `.env.example`。

必须改的几项：

| 变量 | 说明 |
|---|---|
| `AIDA_DB_USER` / `AIDA_DB_PASSWORD` | 需与 `deploy/.env` 的 `MYSQL_USER` / `MYSQL_PASSWORD` 一致 |
| `AIDA_REDIS_PASSWORD` | 同容器侧 |
| `AIDA_INTERNAL_TOKEN` / `AIDA_AGENT_INTERNAL_TOKEN` | 三端共享的内部令牌，必须相同 |
| `AIDA_JWT_SECRET` | 至少 32 字节随机串 |
| `AIDA_MASTER_KEY` | 加密模型 Key 的主密钥；桌面版留空则自动生成到数据目录，**务必备份** |

模型不在 `.env` 里配，而是在应用「设置 → 模型」页写入数据库（密钥用主密钥加密存储）。

## 验收

每个里程碑都有可重跑的端到端脚本，不依赖人工点页面：

```bash
python scripts/e2e-m1.py        # 会操作电脑
python scripts/e2e-m2.py        # 复杂任务 + 定时
python scripts/e2e-m3.py        # 知识库
python scripts/e2e-m5-3.py      # RBAC + 沙箱
python scripts/e2e-packaged.py  # 打包版启动
python scripts/e2e-openclaw.py  # IM 接入
```

单测：

```bash
cd backend && mvn test          # 200 项
cd agent && pytest -q           # 186 项
```

## 文档

| 文档 | 内容 |
|---|---|
| [`docs/AIDA.md`](docs/AIDA.md) | 五阶段规划（原始需求） |
| [`docs/AIDA-SPEC-v1.md`](docs/AIDA-SPEC-v1.md) | 开发规格书：16 章，所有架构决策以此为准 |
| [`docs/AIDA-plan.md`](docs/AIDA-plan.md) | 里程碑、验收口径、进度记录 |
| [`docs/RUN.md`](docs/RUN.md) | 本地运行、排障、IM 接入步骤 |
| [`docs/adr/`](docs/adr/) | 架构决策记录（ADR） |
| [`docs/开发总结/`](docs/开发总结/) | 每个里程碑的交付与偏离点 |

## 已知限制

- **仅 Windows**：桌面壳、沙箱（Job Object）、安装器都依赖 Windows API
- **单机部署**：面向个人 / 小团队单机使用，不是多租户 SaaS；`server` profile 可跑容器化后端，但没有水平扩展设计
- **安装器与托盘未完整验证**：受限桌面环境下安装器无法落盘、托盘图标可能不可用（已降级为"关窗口即退出"）
- **IM 接入依赖 OpenClaw**：需本机安装并登录对应插件；AIDA 只监听 `127.0.0.1`，两者必须同机
- **Embedding 需自备**：DeepSeek 等对话模型没有 embedding 接口，知识库需另配（如本地 Ollama `bge-m3`、通义 `text-embedding-v3`）

## 许可

[MIT](LICENSE) © 2026 Fish

可自由使用、修改、分发、商用，保留版权声明与许可声明即可。软件按「原样」提供，不附带任何担保。
