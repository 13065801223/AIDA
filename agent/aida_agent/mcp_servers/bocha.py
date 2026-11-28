"""内置 MCP 连接器：博查（Bocha）联网搜索。

为什么要自己写一个，而不是用官方 `bocha-search-mcp`：
官方包只有两种形态——PyPI 上的 0.0.1（依赖矩阵已断裂：`mcp[cli]>=1.6` 与新版 pydantic
不兼容，实测 `ImportError: eval_type_backport`）和 GitHub 源码（国内网络经常拉不下来）。
博查本身只是两个 REST 接口，薄封装 120 行比拖着 uv/Python/GitHub 三件套稳。

协议部分手写 JSON-RPC（与 tests/fake_mcp_server.py 同构）：
initialize / tools/list / tools/call / ping。刻意不引 `mcp` SDK——
这个连接器要能在 agent 的任意 Python 里跑起来，少一个依赖就少一次装不上的机会。

AIDA 侧用保留名 `@aida/bocha` 启动（见 mcp/config.py），由 agent 换成
`<当前解释器> -m aida_agent.mcp_servers.bocha`，所以模板里不用写死路径。
"""

from __future__ import annotations

import json
import os
import sys
import urllib.error
import urllib.request
from typing import Any

API_WEB = "https://api.bochaai.com/v1/web-search"
API_AI = "https://api.bochaai.com/v1/ai-search"
TIMEOUT_SEC = 30
MAX_RESULTS = 20

TOOLS = [
    {
        "name": "bocha_web_search",
        "description": "全网网页搜索，返回标题、链接、摘要与发布时间。适合查时效性信息。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "搜索词"},
                "count": {"type": "integer", "description": "返回条数 1-20，默认 8"},
                "freshness": {
                    "type": "string",
                    "description": "时间范围：noLimit / oneDay / oneWeek / oneMonth / oneYear，"
                                   "或 YYYY-MM-DD 与 YYYY-MM-DD..YYYY-MM-DD",
                },
                "summary": {"type": "boolean", "description": "是否要长摘要（更耗额度）"},
            },
            "required": ["query"],
        },
    },
    {
        "name": "bocha_ai_search",
        "description": "语义增强搜索：返回结构化模态卡（天气、百科、医疗等）与网页结果。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "搜索词"},
                "count": {"type": "integer", "description": "返回条数 1-20，默认 8"},
                "freshness": {"type": "string", "description": "时间范围，同 web_search"},
            },
            "required": ["query"],
        },
    },
]


class BochaError(RuntimeError):
    pass


def _call_api(endpoint: str, payload: dict[str, Any]) -> dict[str, Any]:
    key = (os.environ.get("BOCHA_API_KEY") or "").strip()
    if not key:
        raise BochaError("缺少环境变量 BOCHA_API_KEY（在 MCP 服务里填 API Key）")
    request = urllib.request.Request(
        endpoint,
        data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        headers={"Authorization": f"Bearer {key}", "Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=TIMEOUT_SEC) as response:
            body = response.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")[:300]
        if exc.code in (401, 403):
            raise BochaError(f"API Key 无效或没有权限（HTTP {exc.code}）：{detail}") from exc
        raise BochaError(f"博查接口返回 HTTP {exc.code}：{detail}") from exc
    except urllib.error.URLError as exc:
        raise BochaError(f"连不上博查接口：{exc.reason}") from exc

    try:
        parsed = json.loads(body)
    except json.JSONDecodeError as exc:
        raise BochaError(f"博查返回的不是 JSON：{body[:200]}") from exc
    if str(parsed.get("code")) not in ("200", "0"):
        raise BochaError(f"博查返回错误：{parsed.get('message') or parsed.get('code')}")
    return parsed


def _format_web(data: dict[str, Any], limit: int) -> str:
    pages = (((data.get("data") or {}).get("webPages") or {}).get("value")) or []
    if not pages:
        return "（没有搜到结果）"
    lines: list[str] = []
    for index, page in enumerate(pages[:limit], start=1):
        title = str(page.get("name") or page.get("title") or "").strip()
        url = str(page.get("url") or "").strip()
        snippet = str(page.get("summary") or page.get("snippet") or "").strip()
        published = str(page.get("datePublished") or page.get("dateLastCrawled") or "").strip()[:10]
        site = str(page.get("siteName") or "").strip()
        head = f"[{index}] {title}"
        if site:
            head += f"（{site}）"
        if published:
            head += f" {published}"
        lines.append(head)
        if url:
            lines.append(url)
        if snippet:
            lines.append(snippet)
        lines.append("")
    return "\n".join(lines).strip()


def _format_ai(data: dict[str, Any]) -> str:
    payload = data.get("data") or {}
    messages = payload.get("messages") or []
    parts: list[str] = []
    for item in messages:
        if not isinstance(item, dict):
            continue
        kind = str(item.get("type") or "")
        content = item.get("content")
        if kind == "webpage" and isinstance(content, dict):
            parts.append(_format_web({"data": {"webPages": {"value": content.get("value") or []}}},
                                     MAX_RESULTS))
        else:
            parts.append(json.dumps(content, ensure_ascii=False)[:1500])
    if not parts:
        # 形状不认识时原样回一段，宁可难看也别丢信息
        return json.dumps(payload, ensure_ascii=False)[:3000]
    return "\n\n".join(part for part in parts if part).strip()


def call_tool(name: str, arguments: dict[str, Any]) -> dict[str, Any]:
    limit = min(MAX_RESULTS, max(1, int(arguments.get("count") or 8)))
    query = str(arguments.get("query") or "").strip()
    if not query:
        return _error("query 不能为空")
    freshness = str(arguments.get("freshness") or "noLimit")
    try:
        if name == "bocha_web_search":
            data = _call_api(API_WEB, {"query": query, "count": limit, "freshness": freshness,
                                       "summary": bool(arguments.get("summary", True))})
            return _text(_format_web(data, limit))
        if name == "bocha_ai_search":
            data = _call_api(API_AI, {"query": query, "count": limit, "freshness": freshness})
            return _text(_format_ai(data))
    except BochaError as exc:
        return _error(str(exc))
    return _error(f"未知工具 {name}")


def _text(content: str) -> dict[str, Any]:
    return {"content": [{"type": "text", "text": content or "（空结果）"}]}


def _error(message: str) -> dict[str, Any]:
    return {"content": [{"type": "text", "text": message}], "isError": True}


# --------------------------------------------------------------------- 协议


def main() -> None:
    for raw in sys.stdin:
        raw = raw.strip()
        if not raw:
            continue
        try:
            message = json.loads(raw)
        except json.JSONDecodeError:
            continue
        method = message.get("method")
        request_id = message.get("id")
        if method == "initialize":
            _reply(request_id, {"protocolVersion": "2024-11-05", "capabilities": {"tools": {}},
                                "serverInfo": {"name": "aida-bocha", "version": "0.1"}})
        elif method in ("notifications/initialized", "notifications/cancelled"):
            continue
        elif method == "tools/list":
            _reply(request_id, {"tools": TOOLS})
        elif method == "tools/call":
            params = message.get("params") or {}
            _reply(request_id, call_tool(str(params.get("name") or ""),
                                         params.get("arguments") or {}))
        elif method == "ping":
            _reply(request_id, {})
        else:
            _error_reply(request_id, -32601, f"不支持的 method：{method}")


def _reply(request_id: Any, result: dict[str, Any]) -> None:
    _write({"jsonrpc": "2.0", "id": request_id, "result": result})


def _error_reply(request_id: Any, code: int, message: str) -> None:
    _write({"jsonrpc": "2.0", "id": request_id, "error": {"code": code, "message": message}})


def _write(payload: dict[str, Any]) -> None:
    sys.stdout.write(json.dumps(payload, ensure_ascii=False) + "\n")
    sys.stdout.flush()


if __name__ == "__main__":
    main()
