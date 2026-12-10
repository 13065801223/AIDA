"""AIDA 的 ACP Server：把 OpenClaw 的远程消息接进 AIDA 的 run 链路。

为什么是 ACP 而不是 HTTP 回调：OpenClaw 的渠道消息只能交给"ACP harness"，
没有"配一个 URL 就转发"的能力；ACP 是 stdio JSON-RPC，由 acpx 拉起本进程。

职责边界（ADR-0005）：
- 本进程只做**管道**：把 prompt 转成一次 AIDA run，把 run 的流式事件转成 ACP 的
  session/update；权限、白名单、口令、审计全部在后端（Java）完成。
- 不持有用户、不判定权限、不落任何业务数据。

运行方式（由 OpenClaw 的 acpx 拉起，不手工运行）：
    python -m aida_agent.acp_server --channel WECHAT --peer <wxid>

后端地址与令牌**自动发现**，不写死在 OpenClaw 配置里：
  1. --backend / AIDA_BACKEND_URL（显式优先）
  2. <data>/desktop/runtime.json 的 backendUrl（桌面启动器每次启动写入，端口变了也跟得上）
  3. 默认 http://127.0.0.1:18080
令牌来源：AIDA_INTERNAL_TOKEN / --token-file / AIDA_INTERNAL_TOKEN_FILE /
         <data>/config/secrets.json 的 internalToken（桌面版安装时生成）

环境变量：
    AIDA_INTERNAL_TOKEN  后端内部令牌（可选，写进环境比命令行安全）
    AIDA_IM_CHANNEL      可选，等价 --channel
    AIDA_IM_PEER         可选，等价 --peer
    AIDA_DESKTOP_RUNTIME 可选，指定 runtime.json 路径（默认 LOCALAPPDATA/AIDA）
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
import time
import uuid

import httpx

from acp import run_agent
from acp.schema import (
    AgentCapabilities,
    AgentMessageChunk,
    InitializeResponse,
    LoadSessionResponse,
    NewSessionResponse,
    PromptCapabilities,
    PromptResponse,
    ResumeSessionResponse,
    TextContentBlock,
)


def log(message: str) -> None:
    # stdout 是 ACP 协议通道，日志一律走 stderr
    print(f"[aida-acp] {message}", file=sys.stderr, flush=True)


def extract_text(prompt) -> str:
    parts: list[str] = []
    for block in prompt or []:
        text = getattr(block, "text", None)
        if text:
            parts.append(text)
    return "\n".join(parts).strip()


class AidaAcpAgent:
    """最小但完整的 AIDA ACP agent。"""

    def __init__(self, channel: str, peer: str, backend: str, token: str, timeout_sec: float) -> None:
        self._channel = channel.upper()
        self._peer = peer
        self._backend = backend.rstrip("/")
        self._token = token
        self._timeout = timeout_sec
        self._conn = None
        self._sessions: dict[str, str] = {}
        self._runs: dict[str, str] = {}
        self._cancelled: set[str] = set()
        self._last_seq: dict[str, int] = {}
        self._client: httpx.AsyncClient | None = None

    # ------------------------------------------------------------------ ACP 生命周期

    def on_connect(self, conn) -> None:
        self._conn = conn
        log("client connected")

    async def initialize(self, protocol_version: int, **kwargs) -> InitializeResponse:
        log(f"initialize protocolVersion={protocol_version}")
        return InitializeResponse(
            protocol_version=protocol_version,
            agent_capabilities=AgentCapabilities(
                load_session=False,
                prompt_capabilities=PromptCapabilities(image=False, audio=False, embedded_context=False),
            ),
        )

    async def authenticate(self, method_id: str, **kwargs):
        return None

    async def new_session(self, cwd: str, **kwargs) -> NewSessionResponse:
        session_id = f"aida-{uuid.uuid4().hex[:12]}"
        self._sessions[session_id] = cwd or ""
        log(f"session/new id={session_id} cwd={cwd}")
        return NewSessionResponse(session_id=session_id)

    async def load_session(self, cwd: str, session_id: str, mcp_servers=None,
                           additional_directories=None, **kwargs) -> LoadSessionResponse:
        """
        进程重启后 acpx 会调 session/load 续用原会话。

        对话上下文不在 harness 里（在 AIDA 的 chat_session + checkpoint），所以这里不需要
        重放历史，只要承认这个 session id 合法即可。不实现它会怎样：Gateway 重启后
        旧 ACP 会话失效，用户必须重新发一次 `/acp spawn ... --bind here`。
        """
        self._sessions[session_id] = cwd or ""
        log(f"session/load id={session_id} cwd={cwd}")
        return LoadSessionResponse()

    async def resume_session(self, session_id: str, cwd: str, additional_directories=None,
                             mcp_servers=None, **kwargs) -> ResumeSessionResponse:
        """同 load_session：不同 acpx 版本走的方法名不一样，两个都认。"""
        self._sessions[session_id] = cwd or ""
        log(f"session/resume id={session_id} cwd={cwd}")
        return ResumeSessionResponse()

    async def cancel(self, session_id: str, **kwargs) -> None:
        self._cancelled.add(session_id)
        run_id = self._runs.get(session_id)
        log(f"session/cancel id={session_id} run={run_id}")
        if run_id:
            try:
                await self._post(f"/internal/v1/im/runs/{run_id}/cancel", {})
            except Exception as ex:  # 取消失败不能让进程崩
                log(f"cancel failed: {ex!r}")

    # ------------------------------------------------------------------ 核心：prompt

    async def prompt(self, session_id: str, prompt, **kwargs) -> PromptResponse:
        text = extract_text(prompt)
        log(f"session/prompt id={session_id} len={len(text)}")
        if not text:
            await self._emit(session_id, "(空消息)")
            return PromptResponse(stop_reason="end_turn")

        msg_id = str(uuid.uuid4())
        try:
            result = await self._post("/internal/v1/im/inbound", {
                "channel": self._channel,
                "accountId": "",
                "peerId": self._peer,
                "msgId": msg_id,
                "clientMsgId": f"acp:{msg_id}",
                "text": text,
            })
        except Exception as ex:
            log(f"inbound failed: {ex!r}")
            await self._emit(session_id, "AIDA 后端不可达（连接失败），这条消息没有执行。请确认电脑上的 AIDA 正在运行。")
            return PromptResponse(stop_reason="refusal")

        status = result.get("status", "")
        reply = result.get("reply")

        if status in ("DROPPED", "RATE_LIMITED", "DISABLED", "DUPLICATE"):
            await self._emit(session_id, reply or "这条消息被入口策略拦下了。")
            return PromptResponse(stop_reason="refusal")

        if status in ("NEED_OTP", "OTP_MISMATCH", "OTP_LOCKED", "OTP_OK", "NEED_PIN"):
            await self._emit(session_id, reply or "需要口令确认。")
            if status == "OTP_OK":
                run_id = result.get("runId")
                if run_id:
                    await self._stream_run(session_id, run_id)
            return PromptResponse(stop_reason="end_turn")

        if status != "ACCEPTED":
            await self._emit(session_id, reply or f"未识别的入口状态：{status}")
            return PromptResponse(stop_reason="end_turn")

        message_id = result.get("messageId")
        run_id = await self._wait_run(message_id)
        if not run_id:
            await self._emit(session_id, "已收到，正在排队执行；完成后结果会回到这里。")
            return PromptResponse(stop_reason="end_turn")

        await self._stream_run(session_id, run_id)
        return PromptResponse(stop_reason="end_turn")

    # ------------------------------------------------------------------ run 事件

    async def _wait_run(self, message_id: str | None) -> str | None:
        if not message_id:
            return None
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            try:
                view = await self._get(f"/internal/v1/im/messages/{message_id}")
                run_id = view.get("runId")
                if run_id:
                    return run_id
                if view.get("status") in ("FAILED", "DROPPED"):
                    return None
            except Exception as ex:
                log(f"poll message failed: {ex!r}")
            await asyncio.sleep(0.4)
        return None

    async def _stream_run(self, session_id: str, run_id: str) -> None:
        self._runs[session_id] = run_id
        buffer = ""
        sent = ""
        last_flush = time.monotonic()
        failed = None
        need_otp = None
        seq = self._last_seq.get(run_id, 0)

        try:
            async with self._client.stream(
                "GET", f"{self._backend}/internal/v1/im/runs/{run_id}/events",
                headers=self._headers(), params={"after": seq}, timeout=self._timeout,
            ) as response:
                event_type = None
                async for line in response.aiter_lines():
                    if session_id in self._cancelled:
                        break
                    if line.startswith("id:"):
                        try:
                            seq = int(line[3:].strip())
                            self._last_seq[run_id] = seq
                        except ValueError:
                            pass
                        continue
                    if line.startswith("event:"):
                        event_type = line[6:].strip()
                    elif line.startswith("data:"):
                        raw = line[5:].strip()
                        try:
                            data = json.loads(raw) if raw else {}
                        except json.JSONDecodeError:
                            continue
                        if event_type == "message.delta":
                            buffer += str(data.get("delta", ""))
                        elif event_type == "tool.approval_required":
                            need_otp = data
                        elif event_type == "run.failed":
                            failed = data
                        elif event_type == "run.completed":
                            break
                    elif line == "":
                        if failed is not None or need_otp is not None:
                            break
                        event_type = None

                    now = time.monotonic()
                    if len(buffer) - len(sent) >= 400 or (now - last_flush) >= 0.5:
                        sent = await self._flush(session_id, buffer, sent)
                        last_flush = now
        except Exception as ex:
            log(f"stream failed: {ex!r}")
            if not sent:
                await self._emit(session_id, f"AIDA 事件流中断：{ex.__class__.__name__}")
                return

        sent = await self._flush(session_id, buffer, sent)
        if need_otp is not None:
            tool = need_otp.get("toolName", "高危操作")
            await self._emit(
                session_id,
                f"\n\n⚠️ 「{tool}」需要确认。请回复 6 位审批 PIN（120 秒内有效）；"
                "连续错 3 次会锁定并取消本次操作。",
            )
        elif failed is not None:
            code = failed.get("code", "UNKNOWN")
            message = failed.get("message", "执行失败")
            await self._emit(session_id, f"执行失败（{code}）：{message}")
        elif not buffer.strip():
            await self._emit(session_id, "本轮没有产生文本输出（可能是纯工具操作，去 AIDA 任务页看详情）。")
        if need_otp is None and failed is None:
            self._last_seq.pop(run_id, None)
        self._runs.pop(session_id, None)
        self._cancelled.discard(session_id)

    async def _flush(self, session_id: str, buffer: str, sent: str) -> str:
        if len(buffer) <= len(sent):
            return sent
        chunk = buffer[len(sent):]
        await self._emit(session_id, chunk)
        return buffer

    async def _emit(self, session_id: str, text: str) -> None:
        if not text or self._conn is None:
            return
        await self._conn.session_update(
            session_id=session_id,
            update=AgentMessageChunk(
                content=TextContentBlock(text=text),
                session_update="agent_message_chunk",
            ),
        )

    # ------------------------------------------------------------------ HTTP

    def _headers(self) -> dict[str, str]:
        return {"X-Internal-Token": self._token, "Content-Type": "application/json"}

    async def _post(self, path: str, body: dict) -> dict:
        if self._client is None:
            raise RuntimeError("http client not ready")
        response = await self._client.post(self._backend + path, json=body,
                                           headers=self._headers(), timeout=30)
        response.raise_for_status()
        payload = response.json()
        return payload.get("data") or {}

    async def _get(self, path: str) -> dict:
        if self._client is None:
            raise RuntimeError("http client not ready")
        response = await self._client.get(self._backend + path, headers=self._headers(), timeout=15)
        response.raise_for_status()
        payload = response.json()
        return payload.get("data") or {}

    async def start(self) -> None:
        self._client = httpx.AsyncClient(timeout=self._timeout)


DEFAULT_BACKEND = "http://127.0.0.1:18080"


def _candidate_data_dirs():
    """桌面数据目录候选：环境变量优先，其次 %LOCALAPPDATA%\\AIDA。"""
    from pathlib import Path

    env = os.environ.get("AIDA_DATA_DIR", "").strip()
    if env:
        yield Path(env)
    local = os.environ.get("LOCALAPPDATA", "").strip()
    if local:
        yield Path(local) / "AIDA"


def _runtime_info() -> dict:
    """启动器写的 runtime.json：端口可能被占用而漂移，不能写死。"""
    import json
    from pathlib import Path

    candidates = []
    explicit = os.environ.get("AIDA_DESKTOP_RUNTIME", "").strip()
    if explicit:
        candidates.append(Path(explicit))
    for data in _candidate_data_dirs():
        candidates.append(data / "desktop" / "runtime.json")
    for path in candidates:
        try:
            if path.is_file():
                return json.loads(path.read_text(encoding="utf-8"))
        except Exception:  # noqa: BLE001 - 读不到就走默认
            continue
    return {}


def resolve_backend(explicit: str) -> str:
    value = (explicit or "").strip()
    if value and value.lower() != "auto":
        return value.rstrip("/")
    env = os.environ.get("AIDA_BACKEND_URL", "").strip()
    if env:
        return env.rstrip("/")
    runtime = _runtime_info()
    url = str(runtime.get("backendUrl") or "").strip()
    if not url and runtime.get("backendPort"):
        url = f"http://127.0.0.1:{runtime['backendPort']}"
    return (url or DEFAULT_BACKEND).rstrip("/")


def resolve_token(explicit_file: str) -> str:
    value = os.environ.get("AIDA_INTERNAL_TOKEN", "").strip()
    if value:
        return value
    import json
    from pathlib import Path

    files = []
    env_file = os.environ.get("AIDA_INTERNAL_TOKEN_FILE", "").strip()
    if explicit_file:
        files.append(Path(explicit_file))
    if env_file:
        files.append(Path(env_file))
    for data in _candidate_data_dirs():
        files.append(data / "config" / "secrets.json")
    for path in files:
        try:
            if not path.is_file():
                continue
            raw = path.read_text(encoding="utf-8").strip()
            if raw.startswith("{"):
                return str(json.loads(raw).get("internalToken", "")).strip()
            return raw
        except Exception:  # noqa: BLE001
            continue
    return ""


async def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description="AIDA ACP Server")
    parser.add_argument("--channel", default=os.environ.get("AIDA_IM_CHANNEL", "WECHAT"))
    parser.add_argument("--peer", default=os.environ.get("AIDA_IM_PEER", ""))
    parser.add_argument("--backend", default="", help="留空=自动发现（runtime.json）")
    parser.add_argument("--timeout", type=float, default=600.0)
    parser.add_argument("--token-file", default="")
    args = parser.parse_args(argv)

    args.backend = resolve_backend(args.backend)
    token = resolve_token(args.token_file)
    if not token:
        log("找不到后端内部令牌（secrets.json/环境变量均为空），拒绝启动")
        raise SystemExit(2)
    if not args.peer:
        log("缺少 --peer（白名单里的 wxid / QQ openid），拒绝启动")
        raise SystemExit(2)

    agent = AidaAcpAgent(args.channel, args.peer, args.backend, token, args.timeout)
    await agent.start()
    log(f"starting channel={agent._channel} peer={agent._peer[:6]}*** backend={agent._backend}")
    await run_agent(agent)


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
