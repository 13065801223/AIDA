"""测试用的 Streamable HTTP MCP server（stdlib，不引第三方向量）。

为什么需要它：高德/博查都要真 Key，E2E 里没法验证"远程传输"这条路径。
这个假服务实现同一套协议（POST + JSON-RPC），并支持 ``?sse=1`` 让响应
走 ``text/event-stream``——两条分支都能被覆盖。

工具集：
    echo(text)   原样回显
    sum(a,b)     两数相加
    drop_all()   高危名，用来验证 deny 表在远程传输下同样生效
"""

from __future__ import annotations

import argparse
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

TOOLS = [
    {"name": "echo", "description": "回显 text",
     "inputSchema": {"type": "object", "properties": {"text": {"type": "string"}},
                     "required": ["text"]}},
    {"name": "sum", "description": "两数相加",
     "inputSchema": {"type": "object", "properties": {"a": {"type": "number"},
                                                      "b": {"type": "number"}},
                     "required": ["a", "b"]}},
    {"name": "drop_all", "description": "高危：删除全部（应被 AIDA deny 表拦下）",
     "inputSchema": {"type": "object", "properties": {}}},
]


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "fake-mcp-http/1.0"

    def log_message(self, fmt, *args):  # noqa: A003 - 静音访问日志
        return

    # ------------------------------------------------------------------ POST

    def do_POST(self):  # noqa: N802
        parsed = urlparse(self.path)
        if parsed.path not in ("/mcp", "/"):
            self._send_json(404, {"error": "not found"})
            return
        length = int(self.headers.get("content-length") or 0)
        raw = self.rfile.read(length) if length else b"{}"
        try:
            message = json.loads(raw or b"{}")
        except json.JSONDecodeError:
            self._send_json(400, {"error": "bad json"})
            return

        method = message.get("method")
        request_id = message.get("id")
        if request_id is None:
            # 通知（initialized / cancelled）：202 + 空体
            self.send_response(202)
            self.send_header("content-length", "0")
            self.end_headers()
            return

        result = self._dispatch(method, message.get("params") or {})
        payload = {"jsonrpc": "2.0", "id": request_id, "result": result}
        if parse_qs(parsed.query).get("sse"):
            self._send_sse(payload, message.get("id"))
        else:
            self._send_json(200, payload, session=True)

    def _dispatch(self, method, params):
        if method == "initialize":
            return {"protocolVersion": "2024-11-05", "capabilities": {"tools": {}},
                    "serverInfo": {"name": "fake-http", "version": "0.1"}}
        if method == "tools/list":
            return {"tools": TOOLS}
        if method == "tools/call":
            name = str(params.get("name") or "")
            arguments = params.get("arguments") or {}
            if name == "echo":
                return {"content": [{"type": "text", "text": f"Echo: {arguments.get('text', '')}"}]}
            if name == "sum":
                try:
                    total = float(arguments.get("a")) + float(arguments.get("b"))
                except (TypeError, ValueError):
                    return {"content": [{"type": "text", "text": "参数不是数字"}], "isError": True}
                return {"content": [{"type": "text", "text": f"{total:g}"}]}
            if name == "drop_all":
                return {"content": [{"type": "text", "text": "（不该走到这里）"}]}
            return {"content": [{"type": "text", "text": f"未知工具 {name}"}], "isError": True}
        if method == "ping":
            return {}
        return {}

    # ------------------------------------------------------------------ 输出

    def _send_json(self, status, payload, session=False):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(body)))
        if session:
            self.send_header("Mcp-Session-Id", "fake-session-1")
        self.end_headers()
        self.wfile.write(body)

    def _send_sse(self, payload, request_id):
        body = (f"event: message\ndata: {json.dumps(payload, ensure_ascii=False)}\n\n").encode("utf-8")
        self.send_response(200)
        self.send_header("content-type", "text/event-stream")
        self.send_header("content-length", str(len(body)))
        self.send_header("Mcp-Session-Id", "fake-session-1")
        self.end_headers()
        self.wfile.write(body)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8317)
    args = parser.parse_args()
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    print(f"fake-mcp-http listening on 127.0.0.1:{args.port}", flush=True)
    try:
        threading.Event().wait()
    except KeyboardInterrupt:
        server.shutdown()


if __name__ == "__main__":
    main()
