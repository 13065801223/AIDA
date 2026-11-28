"""MCP 工具到 AIDA 工具的映射（命名、schema、结果）。

三条约定：

1. **名字带前缀**：``mcp__<server>__<tool>``。不加前缀的话，某个 server 只要有个
   叫 ``bash`` 的工具，就会和内置 bash 撞名——而权限表是按名字匹配的，撞名等于
   让外部工具冒充内置工具。
2. **schema 原样透传**：MCP 的 ``inputSchema`` 本身就是 JSON Schema，和 OpenAI
   function calling 的 ``parameters`` 同构，不做二次翻译（翻译会丢 enum/format）。
3. **结果统一成 ToolResult**：与内置工具同构，图和前端都不用区分来源。
"""

from __future__ import annotations

import hashlib
import re
from typing import Any

from ..tools.result import ToolResult

PREFIX = "mcp__"
_NAME_MAX = 64
_ILLEGAL = re.compile(r"[^A-Za-z0-9_-]")

ERR_MCP = "MCP_TOOL_ERROR"
ERR_MCP_UNAVAILABLE = "MCP_UNAVAILABLE"


def qualified_name(server: str, tool: str) -> str:
    """``context7`` + ``resolve-library-id`` → ``mcp__context7__resolve-library-id``。"""
    name = f"{PREFIX}{_slug(server)}__{_slug(tool)}"
    if len(name) <= _NAME_MAX:
        return name
    # OpenAI 的 function name 上限 64：截断并用自己的短哈希兜底唯一性
    digest = hashlib.sha1(name.encode("utf-8")).hexdigest()[:8]
    return f"{name[: _NAME_MAX - 9]}_{digest}"


def _slug(value: str) -> str:
    cleaned = _ILLEGAL.sub("_", str(value or "").strip())
    return cleaned or "unnamed"


def openai_schema(server: str, tool: dict[str, Any]) -> dict[str, Any]:
    """MCP tools/list 的一项 → OpenAI function 声明。"""
    parameters = tool.get("inputSchema")
    if not isinstance(parameters, dict) or parameters.get("type") != "object":
        # 有些 server 只给 properties，不给 type；补全比拒绝更实用
        if isinstance(parameters, dict) and "properties" in parameters:
            parameters = {"type": "object", **parameters}
        else:
            parameters = {"type": "object", "properties": {}}
    description = str(tool.get("description") or "").strip()
    if len(description) > 900:
        description = description[:900] + "…"
    return {
        "type": "function",
        "function": {
            "name": qualified_name(server, str(tool.get("name") or "")),
            "description": f"[MCP:{server}] {description}" if description else f"[MCP:{server}]",
            "parameters": parameters,
        },
    }


def result_from(server: str, payload: Any) -> ToolResult:
    """``tools/call`` 的 result → ToolResult。

    MCP 的内容是数组（text / image / resource），模型只需要文本；
    图片与二进制转成占位说明，避免把 base64 灌进上下文。
    """
    if not isinstance(payload, dict):
        return ToolResult.failure(ERR_MCP, f"{server} 返回了非对象结果")
    blocks = payload.get("content")
    parts: list[str] = []
    if isinstance(blocks, list):
        for block in blocks:
            if not isinstance(block, dict):
                continue
            kind = block.get("type")
            if kind == "text":
                parts.append(str(block.get("text") or ""))
            elif kind == "image":
                parts.append(f"[图片 {block.get('mimeType') or 'image'}]")
            elif kind == "resource":
                resource = block.get("resource") or {}
                parts.append(f"[资源 {resource.get('uri') or ''}]")
            else:
                parts.append(f"[{kind or '未知内容'}]")
    if not parts and isinstance(payload.get("structuredContent"), dict):
        parts.append(str(payload["structuredContent"]))
    text = "\n".join(part for part in parts if part).strip()
    if payload.get("isError"):
        return ToolResult.failure(ERR_MCP, text or f"{server} 工具执行失败")
    return ToolResult.success(text or f"（{server} 返回空结果）")
