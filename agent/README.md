# AIDA Agent（M0 骨架）

Python 智能层，只被 Spring Boot 通过内部 REST + SSE 调用，不对外网暴露。

## M0 范围

| 接口 | 说明 |
|------|------|
| `GET /health` | 探活，免 token |
| `POST /internal/v1/echo/stream` | SSE 逐字回显，需要 `X-Internal-Token` |

不建 LangGraph 图、不接 LLM —— 图与模型在 M1 落地。

## 环境要求

- Python 3.11（**不要用 3.13**，pywin32 / playwright 生态更稳）
- 包管理 uv

## 初始化

```powershell
cd agent
py -3.11 -m venv .venv
uv pip install --python .venv\Scripts\python.exe -e .
```

## 配置

全部来自仓库根 `.env`（见根目录 `.env.example`）：

| 变量 | 说明 |
|------|------|
| `AIDA_AGENT_HOST` | 监听地址，必须是回环地址；缺失则拒绝启动 |
| `AIDA_AGENT_PORT` | 监听端口 |
| `AIDA_AGENT_INTERNAL_TOKEN` | 内部凭证，>= 32 字符，必须与 backend 一致 |
| `AIDA_AGENT_ECHO_CHAR_DELAY_MS` | 逐字输出间隔，默认 100ms |

## 启动

```powershell
cd agent
.venv\Scripts\python.exe -m aida_agent
```

## 自测

```powershell
# 端口来自 .env 的 AIDA_AGENT_HOST / AIDA_AGENT_PORT
curl.exe "http://$env:AIDA_AGENT_HOST:$env:AIDA_AGENT_PORT/health"

curl.exe -N -X POST "http://$env:AIDA_AGENT_HOST:$env:AIDA_AGENT_PORT/internal/v1/echo/stream" `
  -H "Content-Type: application/json" `
  -H "X-Internal-Token: $env:AIDA_AGENT_INTERNAL_TOKEN" `
  -d '{\"runId\":\"01J0000000000000000000000\",\"text\":\"hello\"}'
```
