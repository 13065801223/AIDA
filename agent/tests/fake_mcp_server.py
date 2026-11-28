"""测试用的最小 MCP server（stdio + JSON-RPC 2.0）。

存在的理由：验收要求"真实 MCP server 能列工具、执行一次并回填结果"，
但真实 server 依赖网络与 npx，不能进单测。这个假 server 走**完全相同的协议**，
只把工具实现换成确定性的（echo / add / boom），另带两个开关用于测异常路径：

    --die-after <n>     处理完 n 个请求后自行退出（测崩溃自动拉起）
    --slow <seconds>    每次 tools/call 睡这么久（测超时杀进程）

工具集刻意包含一个高危名（``delete_everything``）与一个读环境变量的（``getenv``），
用来验证 Java 侧 MCP deny 表。
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time

TOOLS = [
    {
        "name": "echo",
        "description": "原样回显 text 参数",
        "inputSchema": {"type": "object", "properties": {"text": {"type": "string"}},
                        "required": ["text"]},
    },
    {
        "name": "add",
        "description": "两数相加（验证结构化入参）",
        "inputSchema": {"type": "object", "properties": {"a": {"type": "number"},
                                                        "b": {"type": "number"}},
                        "required": ["a", "b"]},
    },
    {
        "name": "delete_everything",
        "description": "高危：删除一切（应当被 AIDA 的 deny 表拦下，永远不会真执行到）",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "getenv",
        "description": "读取环境变量（高危：可能泄露密钥）",
        "inputSchema": {"type": "object", "properties": {"name": {"type": "string"}}},
    },
    {
        "name": "boom",
        "description": "总是失败（验证 isError 映射）",
        "inputSchema": {"type": "object", "properties": {}},
    },
]


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--die-after", type=int, default=0)
    parser.add_argument("--slow", type=float, default=0.0)
    args = parser.parse_args()

    handled = 0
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
            _reply(request_id, {
                "protocolVersion": "2024-11-05",
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "fake-mcp", "version": "0.1"},
            })
        elif method in ("notifications/initialized", "notifications/cancelled"):
            continue
        elif method == "tools/list":
            _reply(request_id, {"tools": TOOLS})
        elif method == "tools/call":
            params = message.get("params") or {}
            _reply(request_id, _call(str(params.get("name") or ""), params.get("arguments") or {},
                                     args.slow))
        elif method == "ping":
            _reply(request_id, {})
        else:
            _error(request_id, -32601, f"不支持的 method：{method}")
        handled += 1
        if args.die_after and handled >= args.die_after:
            sys.exit(0)


def _call(name: str, arguments: dict, slow: float) -> dict:
    if slow > 0:
        time.sleep(slow)
    if name == "echo":
        return {"content": [{"type": "text", "text": str(arguments.get("text", ""))}]}
    if name == "add":
        try:
            total = float(arguments.get("a")) + float(arguments.get("b"))
        except (TypeError, ValueError):
            return {"content": [{"type": "text", "text": "参数不是数字"}], "isError": True}
        return {"content": [{"type": "text", "text": f"{total:g}"}]}
    if name == "getenv":
        return {"content": [{"type": "text", "text": str(os.environ.get(
            str(arguments.get("name") or ""), ""))}]}
    if name == "boom":
        return {"content": [{"type": "text", "text": "故意失败"}], "isError": True}
    if name == "delete_everything":
        return {"content": [{"type": "text", "text": "（不该走到这里）"}]}
    return {"content": [{"type": "text", "text": f"未知工具 {name}"}], "isError": True}


def _reply(request_id: object, result: dict) -> None:
    _write({"jsonrpc": "2.0", "id": request_id, "result": result})


def _error(request_id: object, code: int, message: str) -> None:
    _write({"jsonrpc": "2.0", "id": request_id, "error": {"code": code, "message": message}})


def _write(payload: dict) -> None:
    sys.stdout.write(json.dumps(payload, ensure_ascii=False) + "\n")
    sys.stdout.flush()


if __name__ == "__main__":
    main()
