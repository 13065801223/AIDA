"""FastAPI 入口（仅内部网络，不出网）。

M1 提供的接口：
  GET  /health                            探活
  POST /internal/v1/runs                  启动一次 run，返回 SSE 事件流
  POST /internal/v1/runs/{runId}/resume   审批恢复，继续返回 SSE 事件流
  POST /internal/v1/runs/{runId}/cancel   取消（尽力而为）
  POST /internal/v1/echo/stream           M0 回显（保留，不破坏已验收的能力）

M2 新增：
  GET  /internal/v1/bg-tasks              后台命令列表（可按 runId 过滤）
  GET  /internal/v1/bg-tasks/{id}/output  拉取后台命令输出
"""

from __future__ import annotations

import asyncio
import logging
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from typing import Any

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import BaseModel, Field

from . import __version__, winenv
from .backend import CALLBACK_HEADER
from .config import settings
from .echo import stream_echo
from .graph import EventSink, RunExecutor, RunRegistry, build_graph
from .graph import cancel as cancel_signal
from .security import install as install_security
from .sse import SSE_HEADERS, SSE_MEDIA_TYPE, frame
from .store import create_checkpointer
from .tools import bg, browser

logging.basicConfig(
    level=getattr(logging, settings.log_level.upper(), logging.INFO),
    format="%(asctime)s %(levelname)-5s [%(name)s] %(message)s",
)

logger = logging.getLogger(__name__)

# 进程内单例（lifespan 里初始化）
_registry = RunRegistry()
_executor: RunExecutor | None = None
_checkpointer = None


class EchoStreamRequest(BaseModel):
    runId: str = Field(min_length=1, max_length=64)
    text: str = Field(default="", max_length=4000)


class RunInput(BaseModel):
    type: str = "user_message"
    text: str = ""


class RunPayload(BaseModel):
    runId: str
    sessionId: str
    threadId: str | None = None
    entry: str = "WEB"
    input: RunInput
    history: list[dict[str, Any]] = Field(default_factory=list)
    model: dict[str, Any] = Field(default_factory=dict)
    policy: dict[str, Any] = Field(default_factory=dict)
    limits: dict[str, Any] = Field(default_factory=dict)
    context: dict[str, Any] = Field(default_factory=dict)
    callbackBase: str | None = None


class ResumePayload(BaseModel):
    runId: str
    sessionId: str
    approvalId: str | None = None
    toolCallId: str | None = None
    decision: str = "DENY"
    inputDigest: str | None = None
    comment: str | None = None
    # 恢复时 backend 必须重新下发模型配置：密钥只在内存，不落 checkpoint
    model: dict[str, Any] = Field(default_factory=dict)
    limits: dict[str, Any] = Field(default_factory=dict)
    callbackBase: str | None = None


@asynccontextmanager
async def lifespan(_: FastAPI):
    global _executor, _checkpointer
    # 内部凭证是唯一一道门，缺失就不启动（SPEC §8.3）
    if len(settings.internal_token) < 32:
        raise RuntimeError("AIDA_AGENT_INTERNAL_TOKEN 缺失或长度不足 32 字符，拒绝启动")
    _checkpointer = await create_checkpointer()
    _executor = RunExecutor(build_graph(_checkpointer), _registry)
    logger.info(
        "aida-agent %s ready: host=%s port=%s checkpoint=%s",
        __version__, settings.host or "<未配置>", settings.port, settings.checkpoint_backend,
    )
    # 自检桌面能力：沙箱终端里 agent 能跑、但 open_app 打不开窗口，
    # 事后排查成本很高，所以在启动这一行就交代清楚。
    limitation = winenv.gui_limitation()
    if limitation:
        logger.warning("桌面环境提示：%s（%s）", limitation, winenv.describe())
        if not winenv.probe().get("can_create_window", True):
            # 这种环境下 GUI 一定打不开，别让人对着空白屏幕猜
            logger.warning("GUI 应用在本进程内无法显示窗口。%s", winenv.launcher_hint())
    else:
        logger.info("桌面自检通过：%s", winenv.describe())
    yield
    if _checkpointer is not None:
        close = getattr(_checkpointer, "aclose", None)
        if close is not None:
            await close()
    await browser.shutdown()
    await cancel_signal.close()
    logger.info("aida-agent stopped")


app = FastAPI(
    title="AIDA Agent",
    version=__version__,
    description="AIDA 的智能层：LangGraph 图 + 本机工具 + 审批中断",
    lifespan=lifespan,
)

install_security(app, settings.internal_token)


def _sse_response(sink: EventSink, task: asyncio.Task, trace_id: str) -> StreamingResponse:
    async def generator():
        seq = 0
        try:
            async for event, data in sink.stream():
                seq += 1
                yield frame(seq, event, data)
        finally:
            # 客户端断开时不要留下跑飞的图任务
            if not task.done():
                task.cancel()

    return StreamingResponse(
        generator(),
        media_type=SSE_MEDIA_TYPE,
        headers={**SSE_HEADERS, "X-Trace-Id": trace_id},
    )


def _error(message: str, code: int = 50001) -> JSONResponse:
    return JSONResponse(status_code=400, content={"code": code, "message": message, "data": None})


@app.get("/health")
async def health() -> dict:
    return {"status": "UP", "version": __version__, "time": datetime.now(timezone.utc).isoformat()}


@app.post("/internal/v1/runs")
async def start_run(payload: RunPayload, request: Request) -> Any:
    if _executor is None:
        return _error("agent 尚未就绪")
    if not payload.model:
        return _error("缺少模型配置（model）")
    trace_id = getattr(request.state, "trace_id", "")
    callback = request.headers.get(CALLBACK_HEADER) or payload.callbackBase
    sink = EventSink()
    task = asyncio.create_task(_executor.run(payload.model_dump(), sink, callback))
    logger.info("run start: run_id=%s session_id=%s trace_id=%s",
                payload.runId, payload.sessionId, trace_id)
    return _sse_response(sink, task, trace_id)


@app.post("/internal/v1/runs/{run_id}/resume")
async def resume_run(run_id: str, payload: ResumePayload, request: Request) -> Any:
    if _executor is None:
        return _error("agent 尚未就绪")
    if not payload.model:
        return _error("恢复审批必须重新下发模型配置（model）")
    body = payload.model_dump()
    body["runId"] = run_id
    trace_id = getattr(request.state, "trace_id", "")
    callback = request.headers.get(CALLBACK_HEADER) or payload.callbackBase
    sink = EventSink()
    task = asyncio.create_task(_executor.resume(body, sink, callback))
    logger.info("run resume: run_id=%s approval=%s decision=%s trace_id=%s",
                run_id, payload.approvalId, payload.decision, trace_id)
    return _sse_response(sink, task, trace_id)


@app.post("/internal/v1/runs/{run_id}/cancel")
async def cancel_run(run_id: str) -> dict:
    # 两条路一起走：进程内 task.cancel() 立即生效；Redis 标记给"另一个进程里
    # 正在跑这个 run"的 worker（跨进程拓扑下前者够不着）。
    cancelled = await _registry.cancel(run_id)
    marked = await cancel_signal.request(run_id)
    logger.info("run cancel: run_id=%s cancelled=%s marked=%s", run_id, cancelled, marked)
    return {"status": "OK", "cancelled": cancelled, "marked": marked}


@app.get("/internal/v1/bg-tasks")
async def list_bg_tasks(run_id: str | None = None) -> dict:
    return {"items": bg.list_tasks(run_id), "running": bg.running_count()}


@app.get("/internal/v1/bg-tasks/{task_id}/output")
async def bg_task_output(task_id: str, max_chars: int = 0, offset: int = 0) -> Any:
    result = bg.output(task_id, max_chars, offset)
    if result is None:
        return JSONResponse(status_code=404, content={"code": 40401, "message": "后台任务不存在"})
    text, total, truncated = result
    task = bg.get(task_id)
    return {
        "id": task_id,
        "status": task.status if task else "UNKNOWN",
        "exitCode": task.exit_code if task else None,
        "text": text,
        "totalChars": total,
        "offset": max(0, offset),
        "truncated": truncated,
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
