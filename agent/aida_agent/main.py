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

M3 新增：
  POST /internal/v1/kb/ingest             解析 + 切片 + 向量化（同步等待，由 TaskBus 驱动）
  POST /internal/v1/kb/search             检索（必须带 userId 过滤）
  POST /internal/v1/kb/forget             文档软删后清理向量

M5 新增：
  GET  /internal/v1/mcp/status            外部 MCP server 与工具状态（排障/界面展示）
  POST /internal/v1/mcp/reload            重读 mcp.json 并重拉进程
  POST /internal/v1/mcp/probe             用给定配置起一次临时客户端，返回工具清单
"""

from __future__ import annotations

import asyncio
import logging
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import BaseModel, Field

from . import __version__, kb, mcp, skills, winenv
from .backend import CALLBACK_HEADER
from .config import settings
from .echo import stream_echo
from .graph import EventSink, RunExecutor, RunRegistry, build_graph
from .graph import cancel as cancel_signal
from .kb.pipeline import IngestFailure, IngestRequest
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


class RunAttachment(BaseModel):
    """一条附件（M3.5）：只有元数据，内容由 agent 通过内部接口现取。"""
    fileId: str
    kind: str = ""
    name: str = ""
    mime: str = ""
    sizeBytes: int = 0
    caption: str = ""


class RunInput(BaseModel):
    type: str = "user_message"
    text: str = ""
    # 图片 / PDF / DOCX / XLSX；最多 4 个（backend 已校验，这里只做形状校验）
    attachments: list[RunAttachment] = Field(default_factory=list)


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
    # M3：检索与记忆要用 userId 做隔离；embedding 每次下发（密钥不落盘）
    userId: str = ""
    embedding: dict[str, Any] | None = None
    knowledge: dict[str, Any] = Field(default_factory=dict)
    # M5：账号级 MCP 服务（env/headers 已由 backend 解密）与技能目录/本轮选中
    mcpServers: list[dict[str, Any]] = Field(default_factory=list)
    skills: list[dict[str, Any]] = Field(default_factory=list)
    activeSkills: list[dict[str, Any]] = Field(default_factory=list)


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
    userId: str = ""
    embedding: dict[str, Any] | None = None
    knowledge: dict[str, Any] = Field(default_factory=dict)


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

    # M5-P2：技能目录（首次启动播种示例）+ MCP 巡检。
    # 都不阻塞启动：MCP 进程留到第一次 run 才拉（见 RunExecutor._prepare_mcp）。
    try:
        skills.seed_examples()
        names = skills.names()
        logger.info("技能目录：%d 个%s", len(names), ("（" + "、".join(names) + "）") if names else "")
    except Exception as exc:  # noqa: BLE001 - 技能是加分项
        logger.warning("技能目录初始化失败（忽略）：%s", exc)
    if settings.mcp_enabled:
        mcp.load()
        mcp.start_monitor()
        logger.info("MCP 配置：%s", mcp.status())
    yield
    await mcp.shutdown()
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


@app.get("/internal/v1/mcp/status")
async def mcp_status() -> dict:
    payload = mcp.status()
    payload["skills"] = skills.names()
    return payload


@app.post("/internal/v1/mcp/reload")
async def mcp_reload() -> dict:
    """重读 mcp.json 并重拉进程（改了配置不用重启 agent）。"""
    await mcp.reload()
    return mcp.status()


class McpProbePayload(BaseModel):
    """探测用的临时配置：字段与下发给 run 的 spec 一致（见 McpServerService.resolved）。"""
    key: str = "probe"
    name: str = ""
    transport: str = "stdio"
    command: str = ""
    args: list[str] = Field(default_factory=list)
    url: str = ""
    env: dict[str, str] = Field(default_factory=dict)
    headers: dict[str, str] = Field(default_factory=dict)
    timeoutSec: float = 60
    startTimeoutSec: float = 90


@app.post("/internal/v1/mcp/probe")
async def mcp_probe(payload: McpProbePayload) -> dict:
    """测试连接：临时起一个客户端拉 tools/list，无论成败都把原因带回去。"""
    from .mcp.config import parse_payload

    spec = payload.model_dump()
    spec["timeoutSec"] = payload.timeoutSec
    spec["startTimeoutSec"] = payload.startTimeoutSec
    specs = parse_payload([spec])
    if not specs:
        return {"ok": False, "tools": [], "error": "配置不完整（stdio 需要 command，http/sse 需要 url）"}
    return await mcp.probe(specs[0])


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


# --------------------------------------------------------------------- 知识库（M3）

class KbIngestPayload(BaseModel):
    documentId: str
    userId: str = ""
    path: str
    fileName: str = ""
    mime: str | None = None
    embedding: dict[str, Any] = Field(default_factory=dict)
    knowledge: dict[str, Any] = Field(default_factory=dict)
    chunk: dict[str, Any] = Field(default_factory=dict)
    batchSize: int = 64
    retry: int = 3
    callbackBase: str | None = None
    progressPath: str = ""
    chunksPath: str = ""


class KbSearchPayload(BaseModel):
    userId: str
    query: str
    topN: int = 5
    topK: int = 20
    embedding: dict[str, Any] = Field(default_factory=dict)
    knowledge: dict[str, Any] = Field(default_factory=dict)


class KbForgetPayload(BaseModel):
    docId: str
    userId: str = ""
    collectionPrefix: str = "aida_kb"


class MemoryForgetPayload(BaseModel):
    memoryIds: list[str] = []
    userId: str = ""
    collection: str = ""
    dim: int = 0


@app.post("/internal/v1/kb/ingest")
async def kb_ingest(payload: KbIngestPayload) -> dict:
    runtime = kb.runtime_from(payload.model_dump(), session_id="", run_id=payload.documentId)
    if runtime is None:
        return {"status": "FAILED", "error": "未配置 embedding 模型（或知识库开关关闭）"}
    path = Path(payload.path)
    if not path.is_file():
        await runtime.close()
        return {"status": "FAILED", "error": f"文件不存在：{payload.path}"}

    chunk_cfg = payload.chunk or {}
    request = IngestRequest(
        document_id=payload.documentId,
        user_id=payload.userId,
        path=path,
        file_name=payload.fileName or path.name,
        model=str((payload.embedding or {}).get("model") or ""),
        collection_prefix=str((payload.knowledge or {}).get("collectionPrefix") or "aida_kb"),
        dim=int((payload.embedding or {}).get("dim") or settings.kb_dim),
        chunk_tokens=int(chunk_cfg.get("tokens") or settings.kb_chunk_tokens),
        chunk_overlap=int(chunk_cfg.get("overlap") or settings.kb_chunk_overlap),
        batch_size=max(1, min(payload.batchSize or settings.kb_embed_batch, 128)),
        retry=max(1, payload.retry or settings.kb_embed_retry),
    )

    async def progress(status: str, done: int, total: int) -> None:
        await runtime.notifier.progress(payload.progressPath, {
            "status": status, "chunks": done, "total": total, "userId": payload.userId,
        })

    async def chunks_sink(rows: list[dict]) -> None:
        await runtime.notifier.chunks(payload.chunksPath,
                                      {"userId": payload.userId, "chunks": rows})

    logger.info("kb ingest start: doc=%s file=%s kind=%s",
                payload.documentId, request.file_name, path.suffix)
    try:
        result = await kb.run_ingest(request, runtime.store, runtime.embedder, progress, chunks_sink)
    except IngestFailure as exc:
        logger.warning("kb ingest 失败：doc=%s err=%s", payload.documentId, exc)
        return {"status": "FAILED", "error": str(exc)}
    except Exception as exc:  # noqa: BLE001 - 任何异常都要有明确失败原因
        logger.exception("kb ingest 异常：doc=%s", payload.documentId)
        return {"status": "FAILED", "error": f"{type(exc).__name__}: {exc}"}
    finally:
        await runtime.close()
    return {
        "status": "READY",
        "chunks": result.chunks,
        "tokens": result.tokens,
        "collection": result.collection,
        "model": result.model,
        "dim": result.dim,
        "kind": result.kind,
    }


@app.post("/internal/v1/kb/search")
async def kb_search(payload: KbSearchPayload) -> dict:
    runtime = kb.runtime_from(payload.model_dump(), session_id="", run_id="")
    if runtime is None:
        return {"hits": [], "error": "未配置 embedding 模型"}
    runtime.retrieval.top_n = max(1, payload.topN or runtime.retrieval.top_n)
    runtime.retrieval.top_k = max(runtime.retrieval.top_n, payload.topK or runtime.retrieval.top_k)
    try:
        hits = await kb.retrieve(payload.query, payload.userId, runtime.store, runtime.embedder,
                                 runtime.retrieval, runtime.model)
    finally:
        await runtime.close()
    return {"hits": [{k: v for k, v in hit.items() if k != "text"} for hit in hits]}


@app.post("/internal/v1/kb/memory/forget")
async def memory_forget(payload: MemoryForgetPayload) -> dict:
    """删除长期记忆的向量点（界面删记忆后由 backend 调用）。

    向量库没有"软删"：不删掉的话，下一次召回仍会把用户刚删的那条取回来。
    集合名按维度推导（``aida_memory_{dim}``），只删给定 id，不碰别人的。
    """
    ids = [item for item in (payload.memoryIds or []) if item]
    if not ids:
        return {"deleted": 0}
    dim = payload.dim or int(config.settings.kb_dim)
    collection = payload.collection or f"aida_memory_{int(dim)}"
    store = kb.store_instance()
    try:
        store.delete_ids(collection, ids)
    except Exception as exc:  # noqa: BLE001
        logger.warning("清理记忆向量失败：collection=%s err=%s", collection, exc)
        return {"deleted": 0, "error": str(exc)}
    logger.info("记忆向量已清理：user=%s count=%s", payload.userId, len(ids))
    return {"deleted": len(ids)}


@app.post("/internal/v1/kb/forget")
async def kb_forget(payload: KbForgetPayload) -> dict:
    """按 docId 清向量：遍历所有知识库集合（换过 embedding 模型时会有多个）。"""
    if not payload.docId:
        return {"deleted": 0}
    store = kb.store_instance()
    deleted = 0
    try:
        collections = store.list_collections(payload.collectionPrefix)
    except Exception as exc:  # noqa: BLE001
        logger.warning("列举向量集合失败：%s", exc)
        return {"deleted": 0, "error": str(exc)}
    for name in collections:
        try:
            store.delete_doc(name, payload.docId, payload.userId or None)
            deleted += 1
        except Exception as exc:  # noqa: BLE001
            logger.warning("清理集合失败：%s err=%s", name, exc)
    logger.info("文档向量已清理：doc=%s collections=%s", payload.docId, deleted)
    return {"deleted": deleted}
