"""文档流水线：解析 → 切片 → embedding → 向量入库 → 回传切片正文。

顺序与失败语义（SPEC §12.2）：

1. 解析失败 = 内容问题，重试也没用，但上层仍会重试一次（可能只是临时 IO）；
2. embedding 失败 = 外部服务问题，`Embedder` 内部已经重试 3 次，仍失败则整份文档失败；
3. **先 upsert 再回传数据库**：如果反了，会出现"库里有切片、向量里没有"，
   检索永远查不到，而状态却是 READY；
4. 回传失败 = 整份失败（上层重试）。切片是幂等的（按 (docId, seq) 判重），
   重跑不会写重。
"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field
from pathlib import Path
from typing import Awaitable, Callable

from ..ids import ulid
from .chunking import Chunk, chunk_markdown, chunk_text, count_tokens
from .code_split import chunk_code
from .embedding import Embedder, EmbeddingError
from .parsers import ParseError, parse
from .store import VectorStore, kb_collection, point_id

logger = logging.getLogger(__name__)

ProgressFn = Callable[[str, int, int], Awaitable[None]]
ChunksFn = Callable[[list[dict]], Awaitable[None]]


class IngestFailure(Exception):
    """流水线失败：消息会原样回给用户与数据库 error 字段。"""


@dataclass
class IngestRequest:
    document_id: str
    user_id: str
    path: Path
    file_name: str
    model: str = ""
    collection_prefix: str = "aida_kb"
    dim: int = 1024
    chunk_tokens: int = 800
    chunk_overlap: int = 100
    batch_size: int = 64
    retry: int = 3
    tags: list[str] = field(default_factory=list)

    @property
    def collection(self) -> str:
        return kb_collection(self.collection_prefix, self.model, self.dim)


@dataclass
class IngestResult:
    chunks: int
    tokens: int
    collection: str
    model: str
    dim: int
    kind: str


def _chunks_of(req: IngestRequest, parsed) -> list[Chunk]:
    if parsed.kind == "markdown":
        return chunk_markdown(parsed.text, req.chunk_tokens, req.chunk_overlap)
    if parsed.kind == "code":
        extension = str(parsed.meta.get("extension") or req.path.suffix.lower())
        return chunk_code(parsed.text, extension, req.chunk_tokens, req.chunk_overlap)
    return chunk_text(parsed.text, req.chunk_tokens, req.chunk_overlap)


async def run_ingest(req: IngestRequest, store: VectorStore, embedder: Embedder,
                     progress: ProgressFn, chunks_sink: ChunksFn) -> IngestResult:
    try:
        parsed = parse(req.path)
    except ParseError as exc:
        raise IngestFailure(str(exc)) from exc
    except Exception as exc:  # noqa: BLE001 - 解析库的异常类型五花八门
        raise IngestFailure(f"{type(exc).__name__}: {exc}") from exc

    chunks = [chunk for chunk in _chunks_of(req, parsed) if chunk.text.strip()]
    if not chunks:
        raise IngestFailure("文档没有可索引的内容（切片为空）")

    collection = req.collection
    store.ensure_collection(collection, req.dim)
    await progress("EMBEDDING", 0, len(chunks))

    total_tokens = 0
    done = 0
    pending_rows: list[dict] = []
    for start in range(0, len(chunks), max(1, req.batch_size)):
        batch = chunks[start:start + max(1, req.batch_size)]
        texts = [chunk.text for chunk in batch]
        try:
            vectors = await embedder.embed(texts)
        except EmbeddingError as exc:
            raise IngestFailure(f"向量化失败（第 {start + 1}-{start + len(batch)} 片）：{exc}") from exc

        points = []
        for chunk, vector, text in zip(batch, vectors, texts):
            chunk_id = ulid()
            pid = point_id(chunk_id)
            total_tokens += chunk.tokens or count_tokens(text)
            points.append({
                "id": pid,
                # 正文同时写进 payload：检索时不必回表就能给出"出处原文"，
                # 也保证向量库单独可读（SPEC §9.1：向量可重建，正文在 DB）
                "payload": {
                    "userId": req.user_id,
                    "docId": req.document_id,
                    "chunkId": chunk_id,
                    "source": req.file_name,
                    "seq": chunk.index,
                    "tags": list(req.tags),
                    "heading": chunk.heading or "",
                    "text": text,
                    "active": True,
                },
                "vector": vector,
            })
            pending_rows.append({
                "id": chunk_id,
                "seq": chunk.index,
                "content": text,
                "tokens": chunk.tokens or count_tokens(text),
                "heading": chunk.heading or "",
                "vectorId": pid,
            })
        store.upsert(collection, points)
        done += len(batch)

        # 正文回传按 100 条一批：批太小网络往返多，批太大单请求体过大
        while len(pending_rows) >= 100:
            await chunks_sink(pending_rows[:100])
            pending_rows = pending_rows[100:]
        await progress("EMBEDDING", done, len(chunks))

    if pending_rows:
        await chunks_sink(pending_rows)

    logger.info("文档解析完成：doc=%s kind=%s chunks=%d tokens=%d collection=%s",
                req.document_id, parsed.kind, len(chunks), total_tokens, collection)
    return IngestResult(chunks=len(chunks), tokens=total_tokens, collection=collection,
                        model=req.model, dim=req.dim, kind=parsed.kind)
