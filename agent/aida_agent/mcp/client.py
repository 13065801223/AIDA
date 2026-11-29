"""MCP stdio 客户端：JSON-RPC 2.0 + 换行分隔（MCP 规范里的 stdio transport）。

为什么不引 `mcp` 官方 SDK：它会把 httpx-sse / sse-starlette / anyio 一串依赖拖进来，
而 AIDA 只用 stdio + 三个方法（initialize / tools/list / tools/call）。
手写这一层约 200 行，好处是**进程生命周期完全可控**——超时能杀进程树、
崩溃能读到 stderr 尾巴，这些恰是 SDK 封装得最深、出问题时最难查的部分。

协议要点（按 MCP 2024-11-05）：
    → {"jsonrpc":"2.0","id":1,"method":"initialize","params":{...}}
    ← {"jsonrpc":"2.0","id":1,"result":{"protocolVersion":...,"capabilities":{...}}}
    → {"jsonrpc":"2.0","method":"notifications/initialized"}      （通知，无 id）
    → {"jsonrpc":"2.0","id":2,"method":"tools/list"}
    → {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":..,"arguments":{..}}}
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import shutil
import subprocess
from collections import deque
from typing import Any

from .. import sandbox
from .config import (McpServerConfig, TRANSPORT_HTTP, TRANSPORT_SSE)
from .errors import McpError

logger = logging.getLogger(__name__)

PROTOCOL_VERSION = "2024-11-05"
CLIENT_NAME = "aida-agent"
_STDERR_TAIL = 20
_MAX_LIST_PAGES = 5


class McpClient:
    def __init__(self, cfg: McpServerConfig) -> None:
        self.cfg = cfg
        self.process: asyncio.subprocess.Process | None = None
        self.server_info: dict[str, Any] = {}
        self._stdout: asyncio.StreamReader | None = None
        self._stderr: asyncio.StreamReader | None = None
        self._pending: dict[int, asyncio.Future] = {}
        self._next_id = 0
        self._reader_task: asyncio.Task | None = None
        self._stderr_task: asyncio.Task | None = None
        self._stderr_tail: deque[str] = deque(maxlen=_STDERR_TAIL)
        self._write_lock = asyncio.Lock()
        # 沙箱作业：MCP 进程一旦挂进去，父进程退出时会被一起收掉（KILL_ON_JOB_CLOSE）
        self._job: sandbox.JobAttachment | None = None

    # ------------------------------------------------------------------ 生命周期

    @property
    def alive(self) -> bool:
        return self.process is not None and self.process.returncode is None

    def stderr_tail(self) -> str:
        return "\n".join(self._stderr_tail)

    async def start(self) -> None:
        """拉起进程并完成握手。失败抛 McpError（调用方决定是否重试）。"""
        if self.alive:
            return
        kwargs: dict[str, Any] = {}
        if os.name == "nt":
            # 不弹控制台窗口：npx / node 会各自新开窗口，用户会以为中毒
            kwargs["creationflags"] = subprocess.CREATE_NO_WINDOW
        env = {**os.environ, **self.cfg.env}
        cwd = self.cfg.cwd or None

        logger.info("启动 MCP server：%s → %s %s", self.cfg.name, self.cfg.command,
                    " ".join(self.cfg.args))
        argv = _resolve_argv(self.cfg)
        try:
            self.process = await asyncio.create_subprocess_exec(
                *argv,
                stdin=asyncio.subprocess.PIPE,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
                env=env, cwd=cwd, **kwargs,
            )
        except (OSError, NotImplementedError) as exc:
            raise McpError(f"无法启动 {self.cfg.name}：{exc}") from exc

        # 挂进作业：内存上限 + 进程数上限 + 父进程退出即清理。
        # 附加失败（非 Windows / 权限不足）只是少一层保护，不影响启动。
        self._job = sandbox.attach(self.process.pid, "mcp")

        self._stdout = self.process.stdout
        self._stderr = self.process.stderr
        self._reader_task = asyncio.create_task(self._read_loop(), name=f"mcp-read-{self.cfg.name}")
        self._stderr_task = asyncio.create_task(self._read_stderr(), name=f"mcp-err-{self.cfg.name}")

        try:
            result = await self._request("initialize", {
                "protocolVersion": PROTOCOL_VERSION,
                "capabilities": {},
                "clientInfo": {"name": CLIENT_NAME, "version": "0.5"},
            }, timeout=self.cfg.start_timeout_sec)
            self.server_info = result or {}
            await self._notify("notifications/initialized", {})
        except Exception:
            await self.close()
            raise
        version = str((self.server_info or {}).get("protocolVersion") or "?")
        logger.info("MCP server 就绪：%s protocol=%s", self.cfg.name, version)

    async def close(self) -> None:
        for task in (self._reader_task, self._stderr_task):
            if task is not None:
                task.cancel()
        self._reader_task = None
        self._stderr_task = None
        self._fail_pending("MCP 连接已关闭")
        process = self.process
        job = self._job
        self._job = None
        self.process = None
        self._stdout = None
        self._stderr = None
        if process is None:
            if job is not None:
                job.close()
            return
        if process.returncode is not None:
            # 已经自己退了：作业句柄仍要关，否则 KILL_ON_JOB_CLOSE 没机会释放
            if job is not None:
                job.close()
            return
        if process.returncode is None:
            try:
                process.terminate()
            except ProcessLookupError:
                pass
            try:
                await asyncio.wait_for(process.wait(), timeout=5)
            except (asyncio.TimeoutError, ProcessLookupError):
                # 挂死的 server 只能杀树：Windows 上 npx 会带一个 node 子进程
                _kill_tree(process, job)
                job = None
                try:
                    await asyncio.wait_for(process.wait(), timeout=5)
                except asyncio.TimeoutError:
                    logger.warning("MCP server 无法结束：%s pid=%s", self.cfg.name, process.pid)
        if job is not None:
            job.close()

    # ------------------------------------------------------------------ 协议

    async def list_tools(self) -> list[dict[str, Any]]:
        tools: list[dict[str, Any]] = []
        cursor: str | None = None
        for _ in range(_MAX_LIST_PAGES):
            params = {"cursor": cursor} if cursor else {}
            result = await self._request("tools/list", params, timeout=self.cfg.timeout_sec)
            page = (result or {}).get("tools") or []
            tools.extend(item for item in page if isinstance(item, dict) and item.get("name"))
            cursor = (result or {}).get("nextCursor")
            if not cursor:
                break
        return tools

    async def call_tool(self, name: str, arguments: dict[str, Any],
                        timeout: float | None = None) -> dict[str, Any]:
        return await self._request(
            "tools/call", {"name": name, "arguments": arguments or {}},
            timeout=timeout or self.cfg.timeout_sec,
        )

    async def ping(self, timeout: float = 10.0) -> bool:
        try:
            await self._request("ping", {}, timeout=timeout)
            return True
        except Exception:  # noqa: BLE001 - 心跳只为探活
            return False

    async def _request(self, method: str, params: dict[str, Any] | None,
                       timeout: float) -> Any:
        if not self.alive or self.process is None or self.process.stdin is None:
            raise McpError(f"{self.cfg.name} 未运行")
        self._next_id += 1
        request_id = self._next_id
        future: asyncio.Future = asyncio.get_running_loop().create_future()
        self._pending[request_id] = future
        payload = {"jsonrpc": "2.0", "id": request_id, "method": method}
        if params is not None:
            payload["params"] = params
        try:
            await self._send(payload)
            return await asyncio.wait_for(future, timeout=timeout)
        except asyncio.TimeoutError as exc:
            # 超时的请求占着 server 的串行处理队列，继续用这个进程只会累积挂死
            logger.warning("MCP 请求超时：server=%s method=%s timeout=%ss",
                           self.cfg.name, method, timeout)
            raise McpError(f"{method} 超时（{timeout:.0f}s）") from exc
        finally:
            self._pending.pop(request_id, None)

    async def _notify(self, method: str, params: dict[str, Any] | None) -> None:
        payload: dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            payload["params"] = params
        await self._send(payload)

    async def _send(self, payload: dict[str, Any]) -> None:
        process = self.process
        if process is None or process.stdin is None:
            raise McpError(f"{self.cfg.name} 未运行")
        data = (json.dumps(payload, ensure_ascii=False) + "\n").encode("utf-8")
        async with self._write_lock:
            try:
                process.stdin.write(data)
                await process.stdin.drain()
            except (BrokenPipeError, ConnectionResetError, RuntimeError) as exc:
                raise McpError(f"{self.cfg.name} 写入失败：{exc}") from exc

    async def _read_loop(self) -> None:
        stream = self._stdout
        if stream is None:
            return
        try:
            while True:
                line = await stream.readline()
                if not line:
                    break
                text = line.decode("utf-8", errors="replace").strip()
                if not text:
                    continue
                try:
                    message = json.loads(text)
                except json.JSONDecodeError:
                    # 有些 server 会往 stdout 打日志；不能因此炸掉整条链路
                    logger.debug("MCP stdout 非 JSON：server=%s %s", self.cfg.name, text[:200])
                    continue
                self._dispatch(message)
        except asyncio.CancelledError:
            raise
        except Exception as exc:  # noqa: BLE001
            logger.warning("MCP 读取中断：server=%s err=%s", self.cfg.name, exc)
        finally:
            self._fail_pending(f"{self.cfg.name} 连接已断开")

    def _dispatch(self, message: dict[str, Any]) -> None:
        if "id" in message and message["id"] in self._pending:
            future = self._pending.pop(int(message["id"]))
            if future.done():
                return
            if "error" in message:
                error = message.get("error") or {}
                future.set_exception(McpError(
                    f"{error.get('message') or 'MCP 错误'}（code={error.get('code')}）"))
            else:
                future.set_result(message.get("result"))
            return
        # 通知（进度、日志）：当前只记录，不参与判定
        method = message.get("method")
        if method:
            logger.debug("MCP 通知：server=%s method=%s", self.cfg.name, method)

    async def _read_stderr(self) -> None:
        stream = self._stderr
        if stream is None:
            return
        try:
            while True:
                line = await stream.readline()
                if not line:
                    break
                text = line.decode("utf-8", errors="replace").rstrip()
                if text:
                    self._stderr_tail.append(text)
                    logger.debug("MCP stderr[%s]：%s", self.cfg.name, text)
        except asyncio.CancelledError:
            raise
        except Exception:  # noqa: BLE001
            return

    def _fail_pending(self, reason: str) -> None:
        for future in list(self._pending.values()):
            if not future.done():
                future.set_exception(McpError(reason))
        self._pending.clear()


def _resolve_builtin(cfg: McpServerConfig) -> list[str]:
    """``@aida/<name>`` → 用**当前解释器**跑内置连接器模块。

    为什么不用 PATH 里的 python：那个可能是 3.11/3.13，也可能是没有 ours 依赖的环境；
    只有 sys.executable 能保证"跑 agent 的这个解释器"。
    PYTHONPATH 里再兜一层包目录，兼容 dev-agent.cmd 用 base 解释器 + PYTHONPATH 的启动方式。
    """
    import sys
    from pathlib import Path

    package_root = Path(__file__).resolve().parent.parent.parent  # .../agent
    env_path = os.environ.get("PYTHONPATH", "")
    parts = [str(package_root)] + [part for part in env_path.split(os.pathsep) if part]
    os.environ["PYTHONPATH"] = os.pathsep.join(parts)
    return [sys.executable, "-m", cfg.builtin_module()]


def _resolve_argv(cfg: McpServerConfig) -> list[str]:
    if cfg.is_builtin:
        return _resolve_builtin(cfg)
    command, args = cfg.command, cfg.args
    """把配置里的 command 变成"能被 CreateProcess 直接执行"的 argv。

    Windows 上 ``npx`` 实际是 ``npx.cmd``，CreateProcess 不认批处理，必须经
    ``cmd /c``。不做这一步的典型症状是 ``[WinError 2] 系统找不到指定的文件``——
    而命令在终端里明明能跑（终端会自己走 PATHEXT）。
    """
    if os.name != "nt":
        return [command, *args]
    resolved = shutil.which(command) or command
    if resolved.lower().endswith((".cmd", ".bat")):
        comspec = os.environ.get("COMSPEC") or "cmd.exe"
        return [comspec, "/c", resolved, *args]
    return [resolved, *args]


def _kill_tree(process: asyncio.subprocess.Process, job: "sandbox.JobAttachment | None" = None) -> None:
    """Windows 上 npx 会派生 node 子进程，只杀父进程会留下孤儿。

    有作业时用 TerminateJobObject（一次收掉整棵树）；没有则退回 taskkill /T。
    """
    if job is not None:
        job.terminate()
        job.close()
        return
    if process.returncode is not None:
        return
    if os.name == "nt":
        try:
            subprocess.run(["taskkill", "/F", "/T", "/PID", str(process.pid)],
                           capture_output=True, timeout=10)
        except (OSError, subprocess.SubprocessError):
            pass
        return
    try:
        process.kill()
    except ProcessLookupError:
        pass


def create_client(cfg: McpServerConfig):
    """按 transport 造客户端。stdio 是默认，远程走 http / sse。

    延迟导入 http_client：只用 stdio 的部署（绝大多数）不必加载 httpx 的 SSE 解析路径。
    """
    if cfg.transport in (TRANSPORT_HTTP, TRANSPORT_SSE):
        from .http_client import McpHttpClient, McpSseClient

        return McpSseClient(cfg) if cfg.transport == TRANSPORT_SSE else McpHttpClient(cfg)
    return McpClient(cfg)
