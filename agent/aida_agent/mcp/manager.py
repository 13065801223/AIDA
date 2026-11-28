"""MCP server 生命周期管理：按 run 装配、懒启动、心跳、崩溃重拉、空闲回收。

与 M5-P2 第一版的区别：那时配置只来自文件、进程级单例；现在配置**按 run 下发**
（账号级 server + 部署级文件 server 合并），所以要处理三件事：

- **配置变更**：同一个 key 的 ``fingerprint()`` 变了（换 Key / 换地址 / 换启动参数），
  必须重建连接，否则改了配置却还是旧进程在跑；
- **按 key 复用**：不同 run 用同一份配置时复用同一个进程/连接，不能每轮重拉；
- **空闲回收**：远程连接和 node 进程都不该常驻，空闲超时后关掉，下次用再拉。

失败隔离原则不变：某个 server 起不来只意味着"少了几个工具"。
"""

from __future__ import annotations

import asyncio
import logging
import time
from dataclasses import dataclass, field
from typing import Any

from ..config import settings
from ..tools.result import ToolResult
from . import tool as tool_map
from .client import create_client
from .config import McpServerConfig, load_servers, merge, parse_payload
from .errors import McpError

logger = logging.getLogger(__name__)

_MONITOR_INTERVAL_SEC = 10.0


@dataclass
class ServerState:
    cfg: McpServerConfig
    client: Any
    tools: dict[str, dict[str, Any]] = field(default_factory=dict)
    failures: int = 0
    next_retry_at: float = 0.0
    last_error: str = ""
    last_used_at: float = 0.0
    calls: int = 0
    restarts: int = 0
    fingerprint: str = ""

    @property
    def ready(self) -> bool:
        return self.client.alive and bool(self.tools)

    def view(self) -> dict[str, Any]:
        process = getattr(self.client, "process", None)
        return {
            "name": self.cfg.key,
            "displayName": self.cfg.name or self.cfg.key,
            "transport": self.cfg.transport,
            "source": self.cfg.source,
            "command": self.cfg.command,
            "running": self.client.alive,
            "pid": process.pid if process is not None and self.client.alive else None,
            "tools": len(self.tools),
            "calls": self.calls,
            "restarts": self.restarts,
            "failures": self.failures,
            "lastError": self.last_error,
        }


class McpManager:
    def __init__(self) -> None:
        self._states: dict[str, ServerState] = {}
        self._tools: dict[str, tuple[str, dict[str, Any]]] = {}
        self._schemas: list[dict[str, Any]] = []
        self._file_servers: list[McpServerConfig] = []
        self._file_loaded = False
        self._lock = asyncio.Lock()
        self._monitor: asyncio.Task | None = None
        self._disabled_reason = ""

    # ------------------------------------------------------------------ 装配

    def load(self) -> None:
        """读文件配置（部署级）。账号级配置由每次 run 的 configure() 提供。"""
        if not settings.mcp_enabled:
            self._disabled_reason = "AIDA_AGENT_MCP_ENABLED=false"
            logger.info("MCP 已关闭：%s", self._disabled_reason)
            return
        self._file_servers = load_servers()
        self._file_loaded = True

    def configure(self, payload: list[dict[str, Any]] | None) -> None:
        """按本轮 run 的账号配置重建期望集合（不启动连接，交给 ensure_ready）。

        合并规则见 ``config.merge``：账号配置覆盖同 key 的文件配置。
        被移除 / 改了指纹的 server 在这里关掉并重建，避免"改了配置还是旧连接"。
        """
        if not settings.mcp_enabled:
            return
        if not self._file_loaded:
            self.load()
        account = parse_payload(payload)
        desired = merge(self._file_servers, account)
        wanted = {cfg.key: cfg for cfg in desired}

        for key in list(self._states.keys()):
            state = self._states[key]
            target = wanted.get(key)
            if target is None:
                logger.info("MCP server 已从配置中移除，关闭：%s", key)
                self._states.pop(key, None)
                asyncio.create_task(_safe_close(state.client))
            elif state.fingerprint != target.fingerprint():
                logger.info("MCP server 配置已变更，重建：%s", key)
                self._states.pop(key, None)
                asyncio.create_task(_safe_close(state.client))

        for key, cfg in wanted.items():
            if key not in self._states:
                self._states[key] = ServerState(cfg=cfg, client=create_client(cfg),
                                                fingerprint=cfg.fingerprint())
            else:
                self._states[key].cfg = cfg
        self._rebuild_cache()

    async def ensure_ready(self, timeout: float | None = None) -> None:
        if not settings.mcp_enabled:
            return
        if not self._file_loaded:
            self.load()
        if not self._states:
            return
        pending = [state for state in self._states.values() if not state.ready]
        if not pending:
            return
        budget = timeout if timeout is not None else settings.mcp_ready_timeout_sec
        try:
            await asyncio.wait_for(
                asyncio.gather(*(self._start(state) for state in pending), return_exceptions=True),
                timeout=max(1.0, budget),
            )
        except asyncio.TimeoutError:
            logger.warning("MCP 就绪等待超时（%.0fs），本轮只注入已就绪的工具", budget)
        self._rebuild_cache()

    def start_monitor(self) -> None:
        if self._monitor is None and settings.mcp_enabled:
            self._monitor = asyncio.create_task(self._monitor_loop(), name="mcp-monitor")

    async def shutdown(self) -> None:
        if self._monitor is not None:
            self._monitor.cancel()
            self._monitor = None
        for state in list(self._states.values()):
            await _safe_close(state.client)
        self._states.clear()
        self._rebuild_cache()

    async def reload(self) -> None:
        """重读文件配置（账号配置要等下一次 run 才刷新）。"""
        for state in list(self._states.values()):
            await _safe_close(state.client)
        self._states.clear()
        self._file_loaded = False
        self._disabled_reason = ""
        self.load()
        await self.ensure_ready()

    # ------------------------------------------------------------------ 工具视图

    def schemas(self) -> list[dict[str, Any]]:
        return list(self._schemas)

    def has(self, name: str) -> bool:
        return name in self._tools

    def server_of(self, tool_name: str) -> str:
        binding = self._tools.get(tool_name)
        return binding[0] if binding else ""

    def status(self) -> dict[str, Any]:
        return {
            "enabled": settings.mcp_enabled,
            "reason": self._disabled_reason,
            "tools": len(self._tools),
            "servers": [state.view() for state in self._states.values()],
        }

    # ------------------------------------------------------------------ 调用

    async def call(self, name: str, args: dict[str, Any]) -> ToolResult:
        binding = self._tools.get(name)
        if binding is None:
            return ToolResult.failure(tool_map.ERR_MCP_UNAVAILABLE, f"未知 MCP 工具：{name}")
        server_key, raw = binding
        state = self._states.get(server_key)
        if state is None:
            return ToolResult.failure(tool_map.ERR_MCP_UNAVAILABLE, f"MCP server 未加载：{server_key}")

        if not state.client.alive:
            # 崩溃 / 被回收后第一次调用就地重连，用户不必知道"它刚才挂了"
            await self._start(state, force=True)
            if not state.client.alive:
                return ToolResult.failure(
                    tool_map.ERR_MCP_UNAVAILABLE,
                    f"MCP server {server_key} 不可用：{state.last_error or '启动失败'}")

        state.calls += 1
        state.last_used_at = time.time()
        tool_name = str(raw.get("name") or "")
        try:
            payload = await state.client.call_tool(tool_name, args)
        except McpError as exc:
            state.last_error = str(exc)
            # 超时 / 断连都不该继续复用这条连接
            if "超时" in str(exc) or not state.client.alive:
                await _safe_close(state.client)
            return ToolResult.failure(tool_map.ERR_MCP, f"{server_key}: {exc}")
        except Exception as exc:  # noqa: BLE001 - 外部进程什么都可能抛
            state.last_error = f"{type(exc).__name__}: {exc}"
            return ToolResult.failure(tool_map.ERR_MCP, f"{server_key}: {state.last_error}")
        state.last_used_at = time.time()
        return tool_map.result_from(server_key, payload)

    # ------------------------------------------------------------------ 内部

    async def _start(self, state: ServerState, force: bool = False) -> None:
        async with self._lock:
            if state.ready and not force:
                return
            now = time.time()
            if not force and now < state.next_retry_at:
                return
            try:
                if state.client.alive:
                    await _safe_close(state.client)
                # 关闭过的连接对象不能复用（httpx client 已 aclose、stdio 管道已断），一律重建
                state.client = create_client(state.cfg)
                await state.client.start()
                raw_tools = await state.client.list_tools()
                state.tools = {}
                for raw in raw_tools:
                    name = tool_map.qualified_name(state.cfg.key, str(raw.get("name")))
                    state.tools[name] = raw
                state.failures = 0
                state.next_retry_at = 0.0
                state.last_error = ""
                state.last_used_at = time.time()
                if force:
                    state.restarts += 1
                logger.info("MCP server 已就绪：%s transport=%s 工具 %d 个",
                            state.cfg.key, state.cfg.transport, len(state.tools))
            except Exception as exc:  # noqa: BLE001 - 起不来只是少几个工具
                state.failures += 1
                state.last_error = f"{type(exc).__name__}: {exc}"
                backoff = min(30.0, settings.mcp_restart_backoff_sec * (2 ** (state.failures - 1)))
                state.next_retry_at = time.time() + backoff
                await _safe_close(state.client)
                logger.warning("MCP server 启动失败：%s（第 %d 次，%.0fs 后重试）%s",
                               state.cfg.key, state.failures, backoff, state.last_error)
                if state.failures == settings.mcp_max_restarts:
                    logger.error("MCP server 连续失败 %d 次，暂停自动重试：%s (%s)",
                                 state.failures, state.cfg.key, state.last_error)
        self._rebuild_cache()

    def _rebuild_cache(self) -> None:
        tools: dict[str, tuple[str, dict[str, Any]]] = {}
        schemas: list[dict[str, Any]] = []
        for key, state in self._states.items():
            if not state.client.alive:
                continue
            for qualified, raw in state.tools.items():
                tools[qualified] = (key, raw)
                schemas.append(tool_map.openai_schema(key, raw))
        self._tools = tools
        self._schemas = schemas

    async def _monitor_loop(self) -> None:
        """巡检：连接没了就拉起；空闲回收；长时间空闲 ping 一次。"""
        while True:
            try:
                await asyncio.sleep(_MONITOR_INTERVAL_SEC)
                now = time.time()
                for state in list(self._states.values()):
                    if state.failures >= settings.mcp_max_restarts:
                        continue
                    idle = now - (state.last_used_at or now)
                    if state.client.alive and settings.mcp_idle_shutdown_sec > 0 \
                            and idle >= settings.mcp_idle_shutdown_sec:
                        logger.info("MCP 连接空闲 %.0fs，回收：%s", idle, state.cfg.key)
                        await _safe_close(state.client)
                        continue
                    if not state.client.alive:
                        if now >= state.next_retry_at:
                            logger.info("检测到 MCP server 不在运行，自动拉起：%s", state.cfg.key)
                            await self._start(state, force=True)
                        continue
                    if idle >= settings.mcp_heartbeat_sec:
                        if not await state.client.ping():
                            state.last_error = "心跳失败"
                            logger.warning("MCP server 心跳失败，准备重连：%s", state.cfg.key)
                            await _safe_close(state.client)
                            await self._start(state, force=True)
                        state.last_used_at = time.time()
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001 - 巡检自己不能死
                logger.warning("MCP 巡检异常（继续）：%s", exc)


async def _safe_close(client: Any) -> None:
    try:
        await client.close()
    except Exception as exc:  # noqa: BLE001
        logger.debug("关闭 MCP 连接失败：%s", exc)


async def probe(cfg: McpServerConfig) -> dict[str, Any]:
    """起一个临时客户端探一次工具清单（界面上的"测试连接"）。"""
    client = create_client(cfg)
    try:
        await client.start()
        tools = await client.list_tools()
        return {
            "ok": True,
            "tools": [{"name": item.get("name"), "description": item.get("description") or ""}
                      for item in tools],
            "error": "",
        }
    except Exception as exc:  # noqa: BLE001 - 探测失败要原样告诉用户
        detail = str(exc)
        tail = (client.stderr_tail() or "").strip()
        if tail:
            detail = f"{detail}；stderr: {tail[-400:]}"
        return {"ok": False, "tools": [], "error": detail}
    finally:
        await _safe_close(client)


manager = McpManager()
