"""检索：向量召回 topK → 词面补分 → 取 topN（SPEC §12.2）。

MVP 的"重排"不引入 cross-encoder（体积与延迟都不划算），而是用
**词面重合度**给向量分加一档：中文查询里专有名词（MOM、Redis、order-service）
向量未必分得清，但字面一定对得上。经验上这一步能把"明明文档里有却没召回"
的概率压下去一截，成本是一次 O(n) 的字符串比较。
"""

from __future__ import annotations

import logging
import re
from dataclasses import dataclass

from .embedding import Embedder, EmbeddingError
from .store import VectorStore, kb_collection

logger = logging.getLogger(__name__)

_WORD = re.compile(r"[A-Za-z0-9_\-]{2,}")
_CJK = re.compile(r"[\u4e00-\u9fff]")

# 停用词：查询里出现但不携带检索信号
_STOPWORDS = {"的", "了", "是", "在", "和", "与", "我", "你", "他", "什么", "怎么", "如何",
              "上次", "那个", "这个", "一下", "告诉", "请问", "哪个", "the", "a", "an", "of",
              "is", "are", "what", "how", "to", "in", "and", "for", "with"}


@dataclass
class RetrievalConfig:
    collection_prefix: str = "aida_kb"
    dim: int = 1024
    top_k: int = 20
    top_n: int = 5
    min_score: float = 0.2
    quote_chars: int = 400


def terms_of(text: str) -> set[str]:
    """粗粒度分词：英文/数字按词，中文按二元组。"""
    tokens = {word.lower() for word in _WORD.findall(text or "")}
    cjk = "".join(_CJK.findall(text or ""))
    for index in range(len(cjk) - 1):
        tokens.add(cjk[index:index + 2])
    for char in cjk:
        tokens.add(char)
    return {token for token in tokens if token not in _STOPWORDS}


def lexical_overlap(query_terms: set[str], text: str) -> float:
    if not query_terms:
        return 0.0
    text_terms = terms_of(text)
    if not text_terms:
        return 0.0
    hit = len(query_terms & text_terms)
    return hit / len(query_terms)


def _quote(text: str, limit: int) -> str:
    clean = re.sub(r"\s+", " ", text or "").strip()
    return clean if len(clean) <= limit else clean[:limit] + "…"


async def retrieve(query: str, user_id: str, store: VectorStore, embedder: Embedder,
                   config: RetrievalConfig, model: str) -> list[dict]:
    """返回 [{docId, docName, chunkId, seq, score, quote, text}]，按相关度降序。"""
    if not query or not query.strip() or not user_id:
        return []
    collection = kb_collection(config.collection_prefix, model, config.dim)
    try:
        vector = await embedder.embed_one(query)
    except EmbeddingError as exc:
        logger.warning("检索跳过（query embedding 失败）：%s", exc)
        return []

    store.ensure_collection(collection, config.dim)
    try:
        hits = store.search(collection, vector, config.top_k, user_id)
    except Exception as exc:  # noqa: BLE001 - 检索失败不能把整轮对话打挂
        logger.warning("向量检索失败（本轮无知识库上下文）：%s", exc)
        return []

    query_terms = terms_of(query)
    ranked: list[dict] = []
    for hit in hits:
        payload = hit.payload or {}
        text = str(payload.get("text") or "")
        if not text:
            continue
        lexical = lexical_overlap(query_terms, text)
        score = 0.75 * float(hit.score) + 0.25 * lexical
        if hit.score < config.min_score:
            continue
        ranked.append({
            "docId": str(payload.get("docId") or ""),
            "docName": str(payload.get("source") or ""),
            "chunkId": str(payload.get("chunkId") or hit.id),
            "seq": int(payload.get("seq") or 0),
            "score": round(score, 4),
            "vectorScore": round(float(hit.score), 4),
            "quote": _quote(text, config.quote_chars),
            "text": text,
        })
    ranked.sort(key=lambda item: item["score"], reverse=True)
    return ranked[:max(1, config.top_n)]
