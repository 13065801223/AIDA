"""向量库抽象（SPEC §9.1 / §12.2）。

- `QdrantServerStore`：dev / server，连 Docker 里的 Qdrant（带 api key）；
- `QdrantLocalStore`：desktop，进程内嵌模式（`QdrantClient(path=...)`）；
- `MemoryVectorStore`：单测用，纯 Python 余弦，不依赖任何外部进程。

**检索必须带 userId 过滤**：这不是"记得加"，而是 `search()` 的必填参数。
多用户隔离在这种设计里只有一处可能出错，而不是十几处。
"""

from __future__ import annotations

import logging
import math
import re
import uuid
from abc import ABC, abstractmethod
from dataclasses import dataclass, field
from pathlib import Path

logger = logging.getLogger(__name__)

VECTOR_NAME = "dense"


def point_id(key: str) -> str:
    """把业务 id（ULID）映射成 Qdrant 能接受的 point id。

    Qdrant 只认无符号整数或 UUID：直接塞 26 位 ULID 会被 400 拒掉。
    用 uuid5 做确定性映射——同一个 chunk 永远得到同一个点，重跑不会写重，
    同时 payload 里保留原始 chunkId，排查时两边能对上。
    """
    return str(uuid.uuid5(uuid.NAMESPACE_URL, f"aida:{key}"))


@dataclass
class Hit:
    id: str
    score: float
    payload: dict = field(default_factory=dict)

    @property
    def text(self) -> str:
        return str(self.payload.get("text") or "")


class VectorStore(ABC):
    @abstractmethod
    def ensure_collection(self, name: str, dim: int) -> None: ...

    @abstractmethod
    def upsert(self, name: str, points: list[dict]) -> int:
        """points: [{"id": str, "vector": list[float], "payload": dict}]"""

    @abstractmethod
    def search(self, name: str, vector: list[float], limit: int, user_id: str,
               active_only: bool = True) -> list[Hit]: ...

    @abstractmethod
    def delete_doc(self, name: str, doc_id: str, user_id: str | None = None) -> None: ...

    @abstractmethod
    def delete_ids(self, name: str, ids: list[str]) -> None: ...

    @abstractmethod
    def scroll(self, name: str, user_id: str, limit: int) -> list[Hit]: ...

    @abstractmethod
    def count(self, name: str, user_id: str) -> int: ...

    def list_collections(self, prefix: str) -> list[str]:
        """列出前缀匹配的集合；换过 embedding 模型时会有多个知识库集合。"""
        return []

    def close(self) -> None:  # pragma: no cover - 大多数实现不需要
        return None


def sanitize_model(model: str) -> str:
    """集合名只保留 [a-z0-9_-]：'text-embedding-v3' 原样保留，空格/斜杠之类换成下划线。"""
    text = (model or "unknown").strip().lower()
    text = re.sub(r"[^a-z0-9_-]+", "_", text).strip("_")
    return (text or "unknown")[:48]


def kb_collection(prefix: str, model: str, dim: int) -> str:
    return f"{prefix or 'aida_kb'}_{sanitize_model(model)}_{int(dim)}"


def memory_collection(prefix: str, dim: int) -> str:
    return f"{prefix or 'aida_memory'}_{int(dim)}"


# ---------------------------------------------------------------------------- Qdrant

class QdrantStore(VectorStore):
    """server 与 local 共用同一份实现，只有 client 构造方式不同。"""

    def __init__(self, client, label: str):
        self._client = client
        self._label = label
        self._indexed: set[str] = set()

    def ensure_collection(self, name: str, dim: int) -> None:
        from qdrant_client.http import models as qm

        try:
            if not self._client.collection_exists(name):
                self._client.create_collection(
                    collection_name=name,
                    vectors_config={VECTOR_NAME: qm.VectorParams(size=int(dim),
                                                                distance=qm.Distance.COSINE)},
                )
                logger.info("已创建向量集合：%s dim=%s (%s)", name, dim, self._label)
        except Exception as exc:  # noqa: BLE001
            # 并发创建时可能撞车：再检查一次存在性，存在就当成功
            if not self._safe_exists(name):
                raise
            logger.debug("集合已存在（并发创建）：%s %s", name, exc)

        if name in self._indexed:
            return
        self._indexed.add(name)
        for field_name, schema in (("userId", qm.PayloadSchemaType.KEYWORD),
                                   ("docId", qm.PayloadSchemaType.KEYWORD),
                                   ("active", qm.PayloadSchemaType.BOOL)):
            try:
                self._client.create_payload_index(name, field_name=field_name, field_schema=schema)
            except Exception:  # noqa: BLE001 - 本地模式不支持索引；不影响正确性
                logger.debug("跳过 payload 索引：%s.%s", name, field_name)

    def _safe_exists(self, name: str) -> bool:
        try:
            return bool(self._client.collection_exists(name))
        except Exception:  # noqa: BLE001
            return False

    def upsert(self, name: str, points: list[dict]) -> int:
        if not points:
            return 0
        from qdrant_client.http import models as qm

        structs = [
            qm.PointStruct(id=point["id"], vector={VECTOR_NAME: list(point["vector"])},
                           payload=point.get("payload") or {})
            for point in points
        ]
        self._client.upsert(collection_name=name, points=structs, wait=True)
        return len(structs)

    def search(self, name: str, vector: list[float], limit: int, user_id: str,
               active_only: bool = True) -> list[Hit]:
        from qdrant_client.http import models as qm

        must = [qm.FieldCondition(key="userId", match=qm.MatchValue(value=user_id))]
        if active_only:
            must.append(qm.FieldCondition(key="active", match=qm.MatchValue(value=True)))
        query_filter = qm.Filter(must=must)
        try:
            result = self._client.query_points(
                collection_name=name, query=list(vector), using=VECTOR_NAME,
                limit=max(1, limit), query_filter=query_filter, with_payload=True)
            points = result.points
        except AttributeError:
            # 老版本 qdrant-client 没有 query_points
            points = self._client.search(
                collection_name=name, query_vector=(VECTOR_NAME, list(vector)),
                limit=max(1, limit), query_filter=query_filter, with_payload=True)
        return [Hit(id=str(point.id), score=float(point.score or 0.0),
                    payload=dict(point.payload or {})) for point in points]

    def delete_doc(self, name: str, doc_id: str, user_id: str | None = None) -> None:
        from qdrant_client.http import models as qm

        must = [qm.FieldCondition(key="docId", match=qm.MatchValue(value=doc_id))]
        if user_id:
            must.append(qm.FieldCondition(key="userId", match=qm.MatchValue(value=user_id)))
        try:
            self._client.delete(collection_name=name,
                                points_selector=qm.FilterSelector(filter=qm.Filter(must=must)),
                                wait=True)
        except Exception as exc:  # noqa: BLE001
            logger.warning("删除文档向量失败：doc=%s err=%s", doc_id, exc)

    def delete_ids(self, name: str, ids: list[str]) -> None:
        if not ids:
            return
        from qdrant_client.http import models as qm

        try:
            self._client.delete(collection_name=name,
                                points_selector=qm.PointIdsList(points=list(ids)), wait=True)
        except Exception as exc:  # noqa: BLE001
            logger.warning("按 id 删除向量失败：%s", exc)

    def scroll(self, name: str, user_id: str, limit: int) -> list[Hit]:
        from qdrant_client.http import models as qm

        try:
            points, _ = self._client.scroll(
                collection_name=name,
                scroll_filter=qm.Filter(must=[
                    qm.FieldCondition(key="userId", match=qm.MatchValue(value=user_id))]),
                limit=max(1, limit), with_payload=True, with_vectors=False)
        except Exception as exc:  # noqa: BLE001
            logger.warning("滚动查询失败：%s", exc)
            return []
        return [Hit(id=str(point.id), score=0.0, payload=dict(point.payload or {}))
                for point in points]

    def count(self, name: str, user_id: str) -> int:
        from qdrant_client.http import models as qm

        try:
            result = self._client.count(
                collection_name=name,
                count_filter=qm.Filter(must=[
                    qm.FieldCondition(key="userId", match=qm.MatchValue(value=user_id))]),
                exact=True)
            return int(result.count)
        except Exception:  # noqa: BLE001
            return 0

    def list_collections(self, prefix: str) -> list[str]:
        try:
            return [item.name for item in self._client.get_collections().collections
                    if item.name.startswith(prefix or "")]
        except Exception:  # noqa: BLE001
            return []

    def close(self) -> None:
        try:
            self._client.close()
        except Exception:  # noqa: BLE001
            pass


def create_store(mode: str, url: str, api_key: str, local_path: str) -> VectorStore:
    from qdrant_client import QdrantClient

    normalized = (mode or "server").strip().lower()
    if normalized == "local":
        Path(local_path).mkdir(parents=True, exist_ok=True)
        client = QdrantClient(path=local_path)
        return QdrantStore(client, f"local:{local_path}")
    if not url:
        raise RuntimeError("AIDA_QDRANT_URL 未配置（mode=server）")
    client = QdrantClient(url=url, api_key=api_key or None, timeout=30, prefer_grpc=False,
                          check_compatibility=False)
    return QdrantStore(client, f"server:{url}")


# ---------------------------------------------------------------------------- 单测用

class MemoryVectorStore(VectorStore):
    """纯内存实现：只服务单测，不参与运行链路。"""

    def __init__(self) -> None:
        self._data: dict[str, dict[str, dict]] = {}

    def ensure_collection(self, name: str, dim: int) -> None:
        self._data.setdefault(name, {})

    def upsert(self, name: str, points: list[dict]) -> int:
        bucket = self._data.setdefault(name, {})
        for point in points:
            bucket[str(point["id"])] = {"vector": list(point["vector"]),
                                        "payload": dict(point.get("payload") or {})}
        return len(points)

    def search(self, name: str, vector: list[float], limit: int, user_id: str,
               active_only: bool = True) -> list[Hit]:
        hits: list[Hit] = []
        for point_id, item in self._data.get(name, {}).items():
            payload = item["payload"]
            if payload.get("userId") != user_id:
                continue
            if active_only and not payload.get("active", True):
                continue
            hits.append(Hit(id=point_id, score=_cosine(vector, item["vector"]), payload=payload))
        hits.sort(key=lambda hit: hit.score, reverse=True)
        return hits[:max(1, limit)]

    def delete_doc(self, name: str, doc_id: str, user_id: str | None = None) -> None:
        bucket = self._data.get(name, {})
        for point_id in [pid for pid, item in bucket.items()
                         if item["payload"].get("docId") == doc_id
                         and (user_id is None or item["payload"].get("userId") == user_id)]:
            bucket.pop(point_id, None)

    def delete_ids(self, name: str, ids: list[str]) -> None:
        bucket = self._data.get(name, {})
        for point_id in ids:
            bucket.pop(point_id, None)

    def scroll(self, name: str, user_id: str, limit: int) -> list[Hit]:
        items = [Hit(id=pid, score=0.0, payload=dict(item["payload"]))
                 for pid, item in self._data.get(name, {}).items()
                 if item["payload"].get("userId") == user_id]
        return items[:max(1, limit)]

    def count(self, name: str, user_id: str) -> int:
        return sum(1 for item in self._data.get(name, {}).values()
                   if item["payload"].get("userId") == user_id)

    def list_collections(self, prefix: str) -> list[str]:
        return [name for name in self._data if name.startswith(prefix or "")]


def _cosine(left: list[float], right: list[float]) -> float:
    if not left or not right or len(left) != len(right):
        return 0.0
    dot = sum(a * b for a, b in zip(left, right))
    norm = math.sqrt(sum(a * a for a in left)) * math.sqrt(sum(b * b for b in right))
    return dot / norm if norm else 0.0
