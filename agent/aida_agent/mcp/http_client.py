"""远程 MCP 客户端：Streamable HTTP 与旧版 SSE（MCP 2024-11-05）。

为什么两种都写：高德官方文档同时给了 ``/mcp``（Streamable HTTP，推荐）和
``/sse``（旧形态），第三方服务里两种都能见到。协议差异只在"消息怎么来回"，
JSON-RPC 的语义完全一样，所以共用一套请求/应答/待办表。

**session 语义**（容易踩）：Streamable HTTP 在 ``initialize`` 的响应头里给
``Mcp-Session-Id``，之后每个请求都要带上；服务端重启后旧 id 会 404，
这时必须重新握手而不是无限重试——所以在 404/410 上标记 need_reinit。
"""

from __future__ import annotations

import asyncio
import json
import logging
from typing import Any

import httpx

from .config import McpServerConfig
from .errors import McpError

logger = logging.getLogger(__name__)

PROTOCOL_VERSION = "2024-11-05"
CLIENT_NAME = "aida-agent"
SESSION_HEADER = "Mcp-Session-Id"
_MAX_SSE_EVENTS = 2000


class _RpcBase:
    """JSON-RPC 的公共部分：id 分配、错误包装、握手参数。"""

    def __init__(self, cfg: McpServerConfig) -> None:
        self.cfg = cfg
        self.server_info: dict[str, Any] = {}
        self._next_id = 0
        self._last_error = ""

    @property
    def alive(self) -> bool:  # 子类覆盖
        return False

    def stderr_tail(self) -> str:
        return self._last_error

    def _initialize_params(self) -> dict[str, Any]:
        return {
            "protocolVersion": PROTOCOL_VERSION,
            "capabilities": {},
            "clientInfo": {"name": CLIENT_NAME, "version": "0.5"},
        }

    def _next_request_id(self) -> int:
        self._next_id += 1
        return self._next_id

    @staticmethod
    def _raise_on_error(message: dict[str, Any]) -> Any:
        if "error" in message:
            error = message.get("error") or {}
            raise McpError(f"{error.get('message') or 'MCP 错误'}（code={error.get('code')}）")
        return message.get("result")

    async def list_tools(self) -> list[dict[str, Any]]:
        tools: list[dict[str, Any]] = []
        cursor: str | None = None
        for _ in range(5):
            params = {"cursor": cursor} if cursor else {}
            result = await self._request("tools/list", params, self.cfg.timeout_sec)
            page = (result or {}).get("tools") or []
            tools.extend(item for item in page if isinstance(item, dict) and item.get("name"))
            cursor = (result or {}).get("nextCursor")
            if not cursor:
                break
        return tools

    async def call_tool(self, name: str, arguments: dict[str, Any],
                        timeout: float | None = None) -> dict[str, Any]:
        return await self._request("tools/call", {"name": name, "arguments": arguments or {}},
                                   timeout or self.cfg.timeout_sec)

    async def ping(self, timeout: float = 10.0) -> bool:
        try:
            await self._request("ping", {}, timeout)
            return True
        except Exception:  # noqa: BLE001 - 心跳只为探活
            return False

    async def _request(self, method: str, params: dict[str, Any] | None,
                       timeout: float) -> Any:  # pragma: no cover - 子类实现
        raise NotImplementedError


class McpHttpClient(_RpcBase):
    """Streamable HTTP：POST 一条 JSON-RPC，响应可能是 JSON 也可能是一段 SSE。"""

    def __init__(self, cfg: McpServerConfig) -> None:
        super().__init__(cfg)
        self._client: httpx.AsyncClient | None = None
        self._session_id: str = ""
        self._ready = False

    @property
    def alive(self) -> bool:
        return self._ready and self._client is not None

    async def start(self) -> None:
        if self.alive:
            return
        self._client = httpx.AsyncClient(
            timeout=httpx.Timeout(self.cfg.timeout_sec, connect=15.0),
            headers={"User-Agent": "aida-agent/0.5", **self.cfg.headers},
            follow_redirects=True,
        )
        try:
            result = await self._request("initialize", self._initialize_params(),
                                         self.cfg.start_timeout_sec, allow_reinit=False)
            self.server_info = result or {}
            await self._notify("notifications/initialized", {})
            self._ready = True
            logger.info("HTTP MCP 就绪：%s url=%s protocol=%s", self.cfg.key, _mask(self.cfg.url),
                        (self.server_info or {}).get("protocolVersion", "?"))
        except Exception:
            await self.close()
            raise

    async def close(self) -> None:
        self._ready = False
        client, self._client = self._client, None
        self._session_id = ""
        if client is not None:
            try:
                await client.aclose()
            except Exception:  # noqa: BLE001
                pass

    async def _notify(self, method: str, params: dict[str, Any] | None) -> None:
        client = self._client
        if client is None:
            raise McpError(f"{self.cfg.key} 未连接")
        body: dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            body["params"] = params
        try:
            await client.post(self.cfg.url, json=body, headers=self._headers())
        except httpx.HTTPError as exc:
            self._last_error = f"{type(exc).__name__}: {exc}"
            raise McpError(f"{self.cfg.key} 通知失败：{exc}") from exc

    async def _request(self, method: str, params: dict[str, Any] | None, timeout: float,
                       allow_reinit: bool = True) -> Any:
        client = self._client
        if client is None:
            raise McpError(f"{self.cfg.key} 未连接")
        request_id = self._next_request_id()
        body: dict[str, Any] = {"jsonrpc": "2.0", "id": request_id, "method": method}
        if params is not None:
            body["params"] = params

        try:
            response = await client.post(self.cfg.url, json=body, headers=self._headers(),
                                         timeout=timeout)
        except httpx.HTTPError as exc:
            self._last_error = f"{type(exc).__name__}: {exc}"
            raise McpError(f"{self.cfg.key} 请求失败：{exc}") from exc

        if response.status_code in (404, 410) and allow_reinit:
            # 服务端重启后 session 失效：重新握手一次，不无限重试
            logger.warning("MCP session 失效，重新握手：%s status=%s", self.cfg.key,
                           response.status_code)
            self._session_id = ""
            self._ready = False
            await self._request("initialize", self._initialize_params(), self.cfg.start_timeout_sec,
                                allow_reinit=False)
            self._ready = True
            return await self._request(method, params, timeout, allow_reinit=False)

        if response.status_code >= 400:
            self._last_error = f"HTTP {response.status_code} {response.text[:200]}"
            raise McpError(f"{self.cfg.key} HTTP {response.status_code}")

        session = response.headers.get(SESSION_HEADER)
        if session:
            self._session_id = session

        content_type = response.headers.get("content-type", "")
        if response.status_code == 202 or not response.content:
            return {}
        if "text/event-stream" in content_type:
            return self._read_sse_response(response.text, request_id)
        try:
            message = response.json()
        except ValueError as exc:
            self._last_error = f"响应不是 JSON：{response.text[:200]}"
            raise McpError(f"{self.cfg.key} 响应不是 JSON") from exc
        return self._pick(message, request_id)

    def _read_sse_response(self, text: str, request_id: int) -> Any:
        """SSE 响应体里可能有多条消息，只取 id 对得上的那条。"""
        message = _find_message_in_sse(text, request_id, _MAX_SSE_EVENTS)
        if message is None:
            raise McpError(f"{self.cfg.key} SSE 响应里没有 id={request_id} 的结果")
        return self._raise_on_error(message)

    def _pick(self, message: Any, request_id: int) -> Any:
        if isinstance(message, list):
            for item in message:
                if isinstance(item, dict) and item.get("id") == request_id:
                    return self._raise_on_error(item)
            raise McpError(f"{self.cfg.key} JSON 响应里没有 id={request_id} 的结果")
        if isinstance(message, dict):
            return self._raise_on_error(message)
        raise McpError(f"{self.cfg.key} 响应格式不支持")

    def _headers(self) -> dict[str, str]:
        headers = {"Content-Type": "application/json",
                   "Accept": "application/json, text/event-stream"}
        if self._session_id:
            headers[SESSION_HEADER] = self._session_id
        return headers


class McpSseClient(_RpcBase):
    """旧版 SSE：GET 长连接收消息，POST 到 endpoint 发消息。"""

    def __init__(self, cfg: McpServerConfig) -> None:
        super().__init__(cfg)
        self._client: httpx.AsyncClient | None = None
        self._post_url: str = ""
        self._pending: dict[int, asyncio.Future] = {}
        self._reader: asyncio.Task | None = None
        self._ready = False

    @property
    def alive(self) -> bool:
        return self._ready and self._reader is not None and not self._reader.done()

    async def start(self) -> None:
        if self.alive:
            return
        self._client = httpx.AsyncClient(
            timeout=httpx.Timeout(None, connect=15.0),
            headers={"User-Agent": "aida-agent/0.5", **self.cfg.headers},
            follow_redirects=True,
        )
        endpoint_ready = asyncio.Event()

        async def reader() -> None:
            client = self._client
            if client is None:
                return
            try:
                async with client.stream("GET", self.cfg.url,
                                         headers={"Accept": "text/event-stream"}) as response:
                    if response.status_code >= 400:
                        raise McpError(f"{self.cfg.key} SSE 连接失败：HTTP {response.status_code}")
                    buffer: list[str] = []
                    event = ""
                    async for line in response.aiter_lines():
                        if line == "":
                            payload = "\n".join(buffer).strip()
                            buffer.clear()
                            if event == "endpoint" and payload:
                                self._post_url = _absolute(self.cfg.url, payload)
                                endpoint_ready.set()
                            elif payload:
                                self._dispatch(payload)
                            event = ""
                            continue
                        if line.startswith(":"):
                            continue
                        if line.startswith("event:"):
                            event = line[6:].strip()
                        elif line.startswith("data:"):
                            buffer.append(line[5:].strip())
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001
                self._last_error = f"{type(exc).__name__}: {exc}"
                logger.warning("SSE 读取中断：%s err=%s", self.cfg.key, exc)
            finally:
                self._fail_pending(f"{self.cfg.key} SSE 连接已断开")

        self._reader = asyncio.create_task(reader(), name=f"mcp-sse-{self.cfg.key}")
        try:
            await asyncio.wait_for(endpoint_ready.wait(), timeout=self.cfg.start_timeout_sec)
        except asyncio.TimeoutError as exc:
            await self.close()
            raise McpError(f"{self.cfg.key} 等待 SSE endpoint 超时") from exc

        result = await self._request("initialize", self._initialize_params(),
                                     self.cfg.start_timeout_sec)
        self.server_info = result or {}
        await self._notify("notifications/initialized", {})
        self._ready = True
        logger.info("SSE MCP 就绪：%s url=%s", self.cfg.key, _mask(self.cfg.url))

    async def close(self) -> None:
        self._ready = False
        if self._reader is not None:
            self._reader.cancel()
            self._reader = None
        self._fail_pending(f"{self.cfg.key} 已关闭")
        client, self._client = self._client, None
        self._post_url = ""
        if client is not None:
            try:
                await client.aclose()
            except Exception:  # noqa: BLE001
                pass

    async def _notify(self, method: str, params: dict[str, Any] | None) -> None:
        body: dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            body["params"] = params
        await self._post(body)

    async def _request(self, method: str, params: dict[str, Any] | None, timeout: float,
                       allow_reinit: bool = True) -> Any:
        request_id = self._next_request_id()
        future: asyncio.Future = asyncio.get_running_loop().create_future()
        self._pending[request_id] = future
        body: dict[str, Any] = {"jsonrpc": "2.0", "id": request_id, "method": method}
        if params is not None:
            body["params"] = params
        try:
            await self._post(body)
            return await asyncio.wait_for(future, timeout=timeout)
        except asyncio.TimeoutError as exc:
            self._last_error = f"{method} 超时"
            raise McpError(f"{self.cfg.key}: {method} 超时（{timeout:.0f}s）") from exc
        finally:
            self._pending.pop(request_id, None)

    async def _post(self, body: dict[str, Any]) -> None:
        client = self._client
        if client is None or not self._post_url:
            raise McpError(f"{self.cfg.key} 未连接")
        try:
            response = await client.post(self._post_url, json=body)
        except httpx.HTTPError as exc:
            self._last_error = f"{type(exc).__name__}: {exc}"
            raise McpError(f"{self.cfg.key} 发送失败：{exc}") from exc
        if response.status_code >= 400:
            self._last_error = f"HTTP {response.status_code} {response.text[:200]}"
            raise McpError(f"{self.cfg.key} HTTP {response.status_code}")

    def _dispatch(self, payload: str) -> None:
        try:
            message = json.loads(payload)
        except json.JSONDecodeError:
            return
        if not isinstance(message, dict):
            return
        request_id = message.get("id")
        if request_id is not None and request_id in self._pending:
            future = self._pending.pop(int(request_id))
            if future.done():
                return
            if "error" in message:
                error = message.get("error") or {}
                future.set_exception(
                    McpError(f"{error.get('message') or 'MCP 错误'}（code={error.get('code')}）"))
            else:
                future.set_result(message.get("result"))
            return
        if message.get("method"):
            logger.debug("SSE 通知：%s %s", self.cfg.key, message.get("method"))

    def _fail_pending(self, reason: str) -> None:
        for future in list(self._pending.values()):
            if not future.done():
                future.set_exception(McpError(reason))
        self._pending.clear()


# --------------------------------------------------------------------- 工具函数

def _find_message_in_sse(text: str, request_id: int, max_events: int) -> dict[str, Any] | None:
    """在 SSE 文本里找 id 匹配的那条消息（其余是心跳/通知，直接跳过）。"""
    buffer: list[str] = []
    events = 0
    for raw in text.splitlines():
        line = raw.strip()
        if line == "":
            if buffer:
                message = _try_json("\n".join(buffer))
                buffer.clear()
                events += 1
                if message is not None and message.get("id") == request_id:
                    return message
                if events > max_events:
                    return None
            continue
        if line.startswith(":") or line.startswith("event:"):
            continue
        if line.startswith("data:"):
            buffer.append(line[5:].strip())
    if buffer:
        message = _try_json("\n".join(buffer))
        if message is not None and message.get("id") == request_id:
            return message
    return None


def _try_json(text: str) -> dict[str, Any] | None:
    try:
        value = json.loads(text)
    except json.JSONDecodeError:
        return None
    return value if isinstance(value, dict) else None


def _absolute(base: str, endpoint: str) -> str:
    if endpoint.startswith("http://") or endpoint.startswith("https://"):
        return endpoint
    if endpoint.startswith("/"):
        from urllib.parse import urlsplit

        parts = urlsplit(base)
        root = f"{parts.scheme}://{parts.netloc}"
        return root + endpoint
    return base.rsplit("/", 1)[0] + "/" + endpoint


def _mask(url: str) -> str:
    """日志里不能出现 key（远程服务通常把 Key 放在 query 里）。"""
    if not url:
        return ""
    if "key=" in url:
        head, _, _tail = url.partition("key=")
        return head + "key=***"
    return url
