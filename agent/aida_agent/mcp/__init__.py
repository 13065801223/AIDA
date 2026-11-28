"""对外出口：图与工具注册表只认这几个函数，不直接碰 client/manager。

依赖方向刻意单向：``mcp`` 依赖 ``tools.result``，``tools`` 只在函数内部
**延迟**导入 ``mcp``（见 ``tools/__init__.py`` 的注释），避免包级循环导入。

注意：这里把单例导成 ``_manager`` 而不是 ``manager``，是为了让
``aida_agent.mcp.manager`` 仍然指向**子模块**——同名会让 ``mcp.manager.load()``
这样的调用在别处变成"在实例上找 load"，排查起来很费时间。
"""

from __future__ import annotations

from typing import Any

from ..tools.result import ToolResult
from .config import TRANSPORT_HTTP, TRANSPORT_SSE, TRANSPORT_STDIO, McpServerConfig
from .manager import manager as _manager
from .manager import probe as _probe

__all__ = ["ensure_ready", "tool_schemas", "has_tool", "call", "status", "reload",
           "shutdown", "load", "start_monitor", "configure", "server_of", "probe",
           "McpServerConfig", "TRANSPORT_HTTP", "TRANSPORT_SSE", "TRANSPORT_STDIO"]


def load() -> None:
    """读文件配置建状态对象（不启动连接）。"""
    _manager.load()


def configure(payload: list[dict[str, Any]] | None) -> None:
    """按本轮 run 下发账号级配置（与文件配置合并）。"""
    _manager.configure(payload)


def start_monitor() -> None:
    """启动后台巡检（崩溃重拉 / 心跳 / 空闲回收）。"""
    _manager.start_monitor()


async def ensure_ready(timeout: float | None = None) -> None:
    await _manager.ensure_ready(timeout)


def tool_schemas() -> list[dict[str, Any]]:
    """OpenAI 兼容声明；未就绪的 server 不出现在这里（不阻塞主链路）。"""
    return _manager.schemas()


def has_tool(name: str) -> bool:
    return _manager.has(name)


def server_of(name: str) -> str:
    """工具属于哪个 server（判定链要按 server 取白名单）。"""
    return _manager.server_of(name)


async def call(name: str, args: dict[str, Any]) -> ToolResult:
    return await _manager.call(name, args or {})


def status() -> dict[str, Any]:
    return _manager.status()


async def reload() -> None:
    await _manager.reload()


async def shutdown() -> None:
    await _manager.shutdown()


async def probe(cfg: McpServerConfig) -> dict[str, Any]:
    return await _probe(cfg)
