"""内部链路保护：X-Internal-Token 校验 + traceId 透传。

只有 `/internal/**` 需要令牌；`/health` 保持免认证，方便探活。
"""

from __future__ import annotations

import hmac
import logging
import time
from uuid import uuid4

from fastapi import Request
from fastapi.responses import JSONResponse

logger = logging.getLogger(__name__)

TRACE_HEADER = "X-Trace-Id"
INTERNAL_TOKEN_HEADER = "x-internal-token"
INTERNAL_PREFIX = "/internal/"


def install(app, internal_token: str) -> None:
    """把中间件挂到 FastAPI 实例上。"""

    @app.middleware("http")
    async def _guard(request: Request, call_next):
        trace_id = request.headers.get(TRACE_HEADER) or uuid4().hex
        request.state.trace_id = trace_id
        started = time.perf_counter()

        if request.url.path.startswith(INTERNAL_PREFIX):
            provided = request.headers.get(INTERNAL_TOKEN_HEADER, "")
            if not internal_token or not hmac.compare_digest(provided, internal_token):
                logger.warning(
                    "internal token rejected: path=%s trace_id=%s", request.url.path, trace_id
                )
                return JSONResponse(
                    status_code=401,
                    content={
                        "code": 10003,
                        "message": "内部凭证无效",
                        "data": None,
                        "traceId": trace_id,
                    },
                    headers={TRACE_HEADER: trace_id},
                )

        response = await call_next(request)
        response.headers[TRACE_HEADER] = trace_id
        logger.info(
            "%s %s -> %s (%.1fms) trace_id=%s",
            request.method,
            request.url.path,
            response.status_code,
            (time.perf_counter() - started) * 1000,
            trace_id,
        )
        return response
