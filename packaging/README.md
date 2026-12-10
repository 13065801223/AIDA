# AIDA 桌面发行（P6）

> 目标：干净 Windows 机器双击安装即用，**零容器**（不需要 MySQL/Redis/Qdrant/MinIO），
> 也不要求用户装 JDK/Python。

## 组成

| 目录 | 内容 | 来源 |
|---|---|---|
| `AIDA.exe` | 窗口壳 + 启动器（WebView2 + 托盘 + 单实例） | `desktop/aida_desktop`（PyInstaller onedir） |
| `aida-update.exe` | 更新助手（等主程序退出后替换目录） | `desktop/aida_desktop/update_helper.py`（onefile） |
| `runtime/` | 裁剪后的 JRE 21 | `jlink`（约 50MB） |
| `backend/aida-backend.jar` | Spring Boot（含前端静态资源） | `mvn package` |
| `agent/aida-agent.exe` | LangGraph + 工具 + 内嵌 Qdrant | PyInstaller onedir（onedir，不是 onefile） |
| `desktop.json` | 默认配置（端口/更新源/JVM 参数） | `desktop/desktop.default.json` |

## 构建

```powershell
# 依赖：JDK 21、Maven、Node 22、Python 3.11、.NET 8 SDK（原生壳 AIDA.Shell.exe）；
#       两个 venv 已装好依赖，Inno Setup 6 由脚本自动查找/解包
desktop\.venv\Scripts\python.exe packaging\build.py
```

产物在 `packaging/dist/`：

- `AIDA-<version>\`：绿色目录，可直接双击
- `AIDA-<version>.zip`：自动更新包（`latest.json` 里的 url 指向它）
- `AIDA-Setup-<version>.exe`：安装包（Inno Setup，装到 `%LOCALAPPDATA%\Programs\AIDA`）
- `latest.json` / `SHA256SUMS.txt`

### 只重打一部分

```powershell
... build.py --skip-frontend --skip-agent      # 只重打壳与安装包
... build.py --update-base-url https://dl.example.com/aida
```

### Inno Setup 找不到时

`build.py` 依次查找：`AIDA_ISCC` 环境变量 → `.tmp/innosetup/is6/app/ISCC.exe` →
常规安装目录。没有 ISCC 时仍会产出绿色目录与 zip，只是没有安装包。

本机没有管理员权限装 Inno Setup，用下面的方式解出一份编译器（已验证可用）：

```powershell
# innoextract 1.9 + Inno Setup 6.2.2，解包后直接调用 app\ISCC.exe
.tmp\innosetup\innoextract.exe -s -d .tmp\innosetup\is6 .tmp\innosetup\is6.exe
```

### 代码签名

设置环境变量后自动签（未设置则跳过，不影响构建）：

```powershell
$env:AIDA_SIGN_CERT = "D:\certs\aida.pfx"
$env:AIDA_SIGN_PASSWORD = "***"
```

时间戳用 DigiCert，SHA256。

## 运行时布局

```
安装目录（只读）  %LOCALAPPDATA%\Programs\AIDA
数据目录          %LOCALAPPDATA%\AIDA
  aida.db           SQLite（业务库，WAL）
  files/ upload/    知识库与聊天附件（本地盘）
  agent/            checkpoint（SQLite）+ 内嵌 Qdrant + 技能目录
  license/          授权文件（启用 License 时）
  logs/             backend.log / agent.log / launcher.log
  desktop.json      用户配置（托盘改自启会写这里）
  config/secrets.json  JWT / 内部令牌（首次启动生成，0600）
```

## 启动时序

1. 读 `desktop.json`、生成/读取密钥
2. 选端口（18080/18000 起，被占用则顺延）
3. 起后端 → 等 `/api/v1/system/health`
4. 起 agent → 等 `/health` 返回 `status=UP`
5. 窗口用一次性令牌自动登录（`/api/v1/auth/desktop-login`），进入聊天页
6. 关窗口 = 收进托盘（任务继续）；托盘「退出」= 按契约顺序停后端 → agent

## 自动更新

1. 托盘「检查更新」或启动后后台检查 `update.manifestUrl`
2. 下载 zip → 校验 SHA256 → 写 `updates/pending.json`
3. 下次启动：`aida-update.exe` 等主进程退出 → 备份安装目录 → 解压覆盖 → 重启
4. 任一步失败自动回滚到 `AIDA.bak`

## 已知限制

- 浏览器工具用系统 Edge（`AIDA_AGENT_BROWSER_CHANNEL=msedge`），不把 Chromium 打进包
- 桌面版默认关闭 IM 入口（OpenClaw 是独立 sidecar）
- License 默认关闭；启用需要 Ed25519 公钥与授权码（见 `docs/开发总结/M5-4-桌面数据层与安装包.md`）
