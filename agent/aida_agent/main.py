"""FastAPI 入口（仅内部网络，不出网）。

M0 提供的接口：
  GET  /health                     探活
  POST /internal/v1/echo/stream    SSE 逐字回显（需要 X-Internal-Token）
"""

from __future__ import annotations

import logging
from contextlib import asynccontextmanager
from datetime import datetime, timezone

from fastapi import FastAPI, Request
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from . import __version__
from .config import settings
from .echo import stream_echo
from .security import install as install_security
from .sse import SSE_HEADERS, SSE_MEDIA_TYPE

logging.basicConfig(
    level=getattr(logging, settings.log_level.upper(), logging.INFO),
    format="%(asctime)s %(levelname)-5s [%(name)s] %(message)s",
)

logger = logging.getLogger(__name__)


class EchoStreamRequest(BaseModel):
    runId: str = Field(min_length=1, max_length=64)
    text: str = Field(default="", max_length=4000)


@asynccontextmanager
async def lifespan(_: FastAPI):
    # 内部凭证是唯一一道门，缺失就不启动（SPEC §8.3）
    if len(settings.internal_token) < 32:
        raise RuntimeError(
            "AIDA_AGENT_INTERNAL_TOKEN 缺失或长度不足 32 字符，拒绝启动"
        )
    logger.info(
        "aida-agent %s ready: host=%s port=%s echo_text=%r delay=%dms",
        __version__,
        settings.host or "<未配置>",
        settings.port,
        settings.echo_text,
        settings.echo_char_delay_ms,
    )
    yield
    logger.info("aida-agent stopped")


app = FastAPI(
    title="AIDA Agent",
    version=__version__,
    description="AIDA 的智能层：M0 只提供探活与 SSE 回显",
    lifespan=lifespan,
)

install_security(app, settings.internal_token)


@app.get("/health")
async def health() -> dict:
    return {
        "status": "UP",
        "version": __version__,
        "time": datetime.now(timezone.utc).isoformat(),
    }


@app.post("/internal/v1/echo/stream")
async def echo_stream(payload: EchoStreamRequest, request: Request) -> StreamingResponse:
    trace_id = getattr(request.state, "trace_id", "")
    logger.info("echo stream start: run_id=%s trace_id=%s", payload.runId, trace_id)
    return StreamingResponse(
        stream_echo(payload.runId, payload.text),
        media_type=SSE_MEDIA_TYPE,
        headers={**SSE_HEADERS, "X-Trace-Id": trace_id},
    )
