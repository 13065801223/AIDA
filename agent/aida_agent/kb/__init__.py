"""知识库运行时的装配点（M3）。

一次 run 需要的三样东西都在这里组装：

- `VectorStore`：按 `AIDA_AGENT_QDRANT_MODE` 选 server / local，进程内缓存；
- `Embedder`：baseUrl / apiKey / model / dim 由 **backend 每次下发**（密钥不落盘）；
- `BackendNotifier`：把引用、进度、记忆回传 Java（只走回环）。

为什么 embedding 配置不放进环境变量：它跟模型设置同源（`model_provider` 表），
放两份就会出现"设置页改了、agent 还在用旧模型"的幽灵问题。
"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from ..config import settings
from .embedding import Embedder, EmbeddingError
from .memory import MemoryConfig
from .notify import BackendNotifier
from .pipeline import IngestFailure, IngestRequest, IngestResult, run_ingest
from .retrieval import RetrievalConfig, retrieve
from .store import Hit, VectorStore, create_store, kb_collection, memory_collection

logger = logging.getLogger(__name__)

__all__ = [
    "Embedder", "EmbeddingError", "Hit", "IngestFailure", "IngestRequest", "IngestResult",
    "KnowledgeRuntime", "MemoryConfig", "RetrievalConfig", "VectorStore",
    "kb_collection", "memory_collection", "run_ingest", "retrieve", "runtime_from",
    "store_instance",
]

_STORE: VectorStore | None = None
_STORE_KEY = ""


def _local_path() -> str:
    configured = (settings.qdrant_local_path or "").strip()
    if configured:
        return configured
    base = Path(settings.data_dir or ".aida-agent")
    return str(base / "qdrant")


def store_instance() -> VectorStore:
    """进程内单例：Qdrant local 模式重复打开目录会锁冲突。"""
    global _STORE, _STORE_KEY
    key = f"{settings.qdrant_mode}|{settings.qdrant_url}|{_local_path()}"
    if _STORE is not None and _STORE_KEY == key:
        return _STORE
    _STORE = create_store(settings.qdrant_mode, settings.qdrant_url,
                          settings.qdrant_api_key, _local_path())
    _STORE_KEY = key
    return _STORE


@dataclass
class KnowledgeRuntime:
    store: VectorStore
    embedder: Embedder
    notifier: BackendNotifier
    retrieval: RetrievalConfig
    memory: MemoryConfig
    user_id: str
    session_id: str = ""
    run_id: str = ""
    model: str = ""
    enabled: bool = True
    extra: dict[str, Any] = field(default_factory=dict)

    async def close(self) -> None:
        await self.embedder.close()


def _to_float(value: Any, default: float) -> float:
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def _to_int(value: Any, default: int) -> int:
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def runtime_from(payload: dict[str, Any], *, session_id: str = "", run_id: str = "") -> KnowledgeRuntime | None:
    """从 run/ingest 请求体装配。缺 embedding 或关闭开关时返回 None（静默降级）。"""
    if not settings.kb_enabled:
        return None
    embedding = payload.get("embedding") or None
    if not isinstance(embedding, dict) or not embedding.get("model"):
        logger.debug("未下发 embedding 配置：跳过知识库与记忆")
        return None
    kb = payload.get("knowledge") if isinstance(payload.get("knowledge"), dict) else {}
    if kb and kb.get("enabled") is False:
        return None
    dim = _to_int(embedding.get("dim"), settings.kb_dim)
    try:
        store = store_instance()
    except Exception as exc:  # noqa: BLE001 - Qdrant 没起来不该让聊天不可用
        logger.warning("向量库不可用，本轮跳过知识库：%s", exc)
        return None

    embedder = Embedder(
        base_url=str(embedding.get("baseUrl") or ""),
        api_key=str(embedding.get("apiKey") or ""),
        model=str(embedding.get("model") or ""),
        dim=dim,
        batch_size=settings.kb_embed_batch,
        retries=settings.kb_embed_retry,
    )
    notifier = BackendNotifier(
        base_url=str(payload.get("callbackBase") or settings.backend_base_url or ""),
        token=settings.backend_token,
        timeout=max(10.0, float(settings.kb_notify_timeout_sec)),
    )
    retrieval = RetrievalConfig(
        collection_prefix=str(kb.get("collectionPrefix") or "aida_kb"),
        dim=dim,
        top_k=_to_int(kb.get("topK"), settings.kb_top_k),
        top_n=_to_int(kb.get("topN"), settings.kb_top_n),
        min_score=_to_float(kb.get("minScore"), settings.kb_min_score),
    )
    memory = MemoryConfig(
        collection_prefix=str(kb.get("memoryCollection") or "aida_memory"),
        dim=dim,
        top_n=_to_int(kb.get("memoryTopN"), settings.kb_memory_top_n),
        dup_threshold=_to_float(kb.get("memoryDupThreshold"), 0.92),
        max_candidates=_to_int(kb.get("memoryMaxCandidates"), 3),
        max_per_user=_to_int(kb.get("maxMemoryPerUser"), 500),
        min_score=_to_float(kb.get("memoryMinScore"), settings.kb_memory_min_score),
    )
    return KnowledgeRuntime(
        store=store,
        embedder=embedder,
        notifier=notifier,
        retrieval=retrieval,
        memory=memory,
        user_id=str(payload.get("userId") or ""),
        session_id=session_id or str(payload.get("sessionId") or ""),
        run_id=run_id or str(payload.get("runId") or ""),
        model=str(embedding.get("model") or ""),
    )
