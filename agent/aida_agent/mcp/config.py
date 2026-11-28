"""MCP 配置：两种来源合一（部署期文件 + 账号级下发）。

- **文件**：``AIDA_AGENT_MCP_CONFIG`` 或 ``<data_dir>/mcp.json``，部署者手工维护，
  改了要重启 agent（或调 ``/internal/v1/mcp/reload``）；
- **下发**：backend 每次 run 在 payload 里带 ``mcpServers``（含解密后的密钥），
  属于"这个账号自己加的服务"，改完下一条消息就生效。

两者按 ``key`` 合并，**下发优先**：同一个 key 在文件里也有时，用账号配置。
这样"页面上删掉"不会被文件里的旧配置复活，而部署期的基础服务仍然兜底。

**故意不读 ``~/.workbuddy/mcp.json``**：那是另一个产品的配置，里面有它自己的令牌；
读别人的配置等于把别人的凭证带进 AIDA 的进程树。
"""

from __future__ import annotations

import json
import logging
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from ..config import settings

logger = logging.getLogger(__name__)

TRANSPORT_STDIO = "stdio"
TRANSPORT_HTTP = "http"
TRANSPORT_SSE = "sse"

# 保留命令前缀：@aida/bocha → 用当前解释器跑 aida_agent.mcp_servers.bocha
BUILTIN_PREFIX = "@aida/"


@dataclass
class McpServerConfig:
    key: str
    name: str = ""
    transport: str = TRANSPORT_STDIO
    command: str = ""
    args: list[str] = field(default_factory=list)
    url: str = ""
    env: dict[str, str] = field(default_factory=dict)
    headers: dict[str, str] = field(default_factory=dict)
    cwd: str = ""
    enabled: bool = True
    allow_tools: list[str] = field(default_factory=list)
    start_timeout_sec: float = 90.0
    timeout_sec: float = 60.0
    source: str = "file"

    @property
    def is_builtin(self) -> bool:
        return self.command.startswith(BUILTIN_PREFIX)

    def builtin_module(self) -> str:
        return "aida_agent.mcp_servers." + self.command[len(BUILTIN_PREFIX):].strip()

    def fingerprint(self) -> str:
        """配置指纹：变了就重启连接（密钥也算在内，换 Key 必须重连）。"""
        payload = {
            "transport": self.transport, "command": self.command, "args": self.args,
            "url": self.url, "env": self.env, "headers": self.headers, "cwd": self.cwd,
        }
        return json.dumps(payload, sort_keys=True, ensure_ascii=False)


def data_dir() -> Path:
    path = Path(settings.data_dir).expanduser()
    if not path.is_absolute():
        path = Path.cwd() / path
    path.mkdir(parents=True, exist_ok=True)
    return path


def config_path() -> Path:
    raw = (settings.mcp_config_path or "").strip()
    if raw:
        return Path(raw).expanduser()
    return data_dir() / "mcp.json"


# --------------------------------------------------------------------- 文件来源

def load_servers() -> list[McpServerConfig]:
    """读文件配置；缺失/格式错都只是"没有文件级 MCP"，不能影响主链路。"""
    path = config_path()
    if not path.is_file():
        logger.info("未配置文件级 MCP server（%s 不存在）", path)
        return []
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        logger.warning("MCP 配置读取失败，按无 server 处理：%s (%s)", path, exc)
        return []

    block: Any = raw.get("mcpServers") if isinstance(raw, dict) else None
    if not isinstance(block, dict):
        logger.warning("MCP 配置缺少 mcpServers 对象：%s", path)
        return []

    servers: list[McpServerConfig] = []
    for name, item in block.items():
        cfg = _parse_item(str(name), item, "file")
        if cfg is not None:
            servers.append(cfg)
    enabled = [server for server in servers if server.enabled]
    logger.info("MCP 文件配置已加载：%s（启用 %d / 共 %d）", path, len(enabled), len(servers))
    return enabled


# --------------------------------------------------------------------- 下发来源

def parse_payload(payload: list[dict[str, Any]] | None) -> list[McpServerConfig]:
    """backend 下发的账号级 server（env/headers 已在 Java 侧解密）。"""
    servers: list[McpServerConfig] = []
    for item in payload or []:
        if not isinstance(item, dict):
            continue
        key = str(item.get("key") or "").strip()
        if not key:
            continue
        transport = str(item.get("transport") or TRANSPORT_STDIO).lower()
        cfg = McpServerConfig(
            key=key,
            name=str(item.get("name") or key),
            transport=transport,
            command=str(item.get("command") or ""),
            args=[str(value) for value in (item.get("args") or [])],
            url=str(item.get("url") or ""),
            env={str(k): str(v) for k, v in (item.get("env") or {}).items()},
            headers={str(k): str(v) for k, v in (item.get("headers") or {}).items()},
            allow_tools=[str(value) for value in (item.get("allowTools") or [])],
            start_timeout_sec=float(item.get("startTimeoutSec") or settings.mcp_start_timeout_sec),
            timeout_sec=float(item.get("timeoutSec") or settings.mcp_call_timeout_sec),
            source="account",
        )
        if cfg.transport == TRANSPORT_STDIO and not cfg.command:
            logger.warning("MCP 账号配置缺少 command，已跳过：%s", key)
            continue
        if cfg.transport in (TRANSPORT_HTTP, TRANSPORT_SSE) and not cfg.url:
            logger.warning("MCP 账号配置缺少 url，已跳过：%s", key)
            continue
        servers.append(cfg)
    if servers:
        logger.info("MCP 账号配置已下发：%d 个", len(servers))
    return servers


def merge(file_servers: list[McpServerConfig],
          account_servers: list[McpServerConfig]) -> list[McpServerConfig]:
    """账号配置覆盖同名文件配置；账号在前（用户自己加的优先）。"""
    merged: dict[str, McpServerConfig] = {}
    for cfg in account_servers:
        merged[cfg.key] = cfg
    for cfg in file_servers:
        merged.setdefault(cfg.key, cfg)
    return list(merged.values())


def _parse_item(name: str, item: Any, source: str) -> McpServerConfig | None:
    if not isinstance(item, dict):
        logger.warning("MCP server 配置形状不对，已跳过：%s", name)
        return None
    transport = str(item.get("transport") or TRANSPORT_STDIO).lower()
    if transport == TRANSPORT_STDIO and not str(item.get("command") or "").strip():
        logger.warning("MCP server 缺少 command，已跳过：%s", name)
        return None
    if transport in (TRANSPORT_HTTP, TRANSPORT_SSE) and not str(item.get("url") or "").strip():
        logger.warning("MCP server 缺少 url，已跳过：%s", name)
        return None
    return McpServerConfig(
        key=name,
        name=str(item.get("name") or name),
        transport=transport,
        command=str(item.get("command") or "").strip(),
        args=[str(value) for value in (item.get("args") or [])],
        url=str(item.get("url") or "").strip(),
        env={str(k): str(v) for k, v in (item.get("env") or {}).items()},
        headers={str(k): str(v) for k, v in (item.get("headers") or {}).items()},
        cwd=str(item.get("cwd") or ""),
        enabled=bool(item.get("enabled", True)),
        allow_tools=[str(value) for value in (item.get("allowTools") or [])],
        start_timeout_sec=float(item.get("startTimeoutSec") or settings.mcp_start_timeout_sec),
        timeout_sec=float(item.get("timeoutSec") or settings.mcp_call_timeout_sec),
        source=source,
    )
