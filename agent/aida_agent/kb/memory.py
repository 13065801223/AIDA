"""长期记忆：抽取 0~3 条、召回 top-5、去重（>0.92 视为同一件事）、淘汰。

三个取舍：

1. **抽取用 utility 模型**（便宜、快），不用主模型：记忆抽取是"整理"，不是"思考"；
2. **去重靠向量而不是字符串**："用户喜欢简洁回答"和"用户不喜欢啰嗦"字面不同、
   意思一样，只有向量能合并；
3. **淘汰只看命中次数与时间**，不看"重要性打分"：让模型给记忆打分，
   它会给出全是 8~9 分的答案，等于没有排序。
"""

from __future__ import annotations

import json
import logging
import re
from dataclasses import dataclass
from datetime import datetime, timezone

from ..ids import ulid
from .embedding import Embedder, EmbeddingError
from .notify import BackendNotifier
from .store import VectorStore, memory_collection, point_id

logger = logging.getLogger(__name__)

FACT, PREFERENCE, EVENT = "FACT", "PREFERENCE", "EVENT"

_EXTRACT_SYSTEM = """你是记忆整理器。从下面这一轮对话里，抽取**值得长期记住**的信息。

只抽这三类：
- FACT：关于用户的稳定事实（项目名、技术栈、机器配置、常用路径）
- PREFERENCE：用户的偏好（回答风格、工具习惯、命名约定）
- EVENT：有长期价值的事件（"上周把 Redis 迁到了 7.4"）

严格规则：
- 0~{max_items} 条，宁缺毋滥；闲聊、一次性问题、对助手的要求都不要抽；
- 每条一句话，不超过 60 字，必须以"用户"开头；
- 只输出 JSON 数组，不要解释、不要 markdown 代码块。没有可记的就输出 []。
格式：[{{"kind":"FACT","content":"用户的项目 MOM 用 Redis 7.4 单机 + 密码认证"}}]
"""


@dataclass
class MemoryConfig:
    collection_prefix: str = "aida_memory"
    dim: int = 1024
    top_n: int = 5
    dup_threshold: float = 0.92
    max_candidates: int = 3
    max_per_user: int = 500
    min_score: float = 0.25


def _collection(config: MemoryConfig) -> str:
    return memory_collection(config.collection_prefix, config.dim)


def _parse_json_array(text: str) -> list[dict]:
    if not text:
        return []
    cleaned = text.strip()
    cleaned = re.sub(r"^```(?:json)?", "", cleaned).strip()
    cleaned = re.sub(r"```$", "", cleaned).strip()
    start, end = cleaned.find("["), cleaned.rfind("]")
    if start < 0 or end <= start:
        return []
    try:
        data = json.loads(cleaned[start:end + 1])
    except json.JSONDecodeError:
        return []
    if not isinstance(data, list):
        return []
    items: list[dict] = []
    for item in data:
        if not isinstance(item, dict):
            continue
        content = str(item.get("content") or "").strip()
        if len(content) < 4:
            continue
        kind = str(item.get("kind") or FACT).upper()
        items.append({"kind": kind if kind in (FACT, PREFERENCE, EVENT) else FACT,
                      "content": content[:400]})
    return items


async def extract(llm, user_text: str, assistant_text: str, max_items: int = 3) -> list[dict]:
    """用 utility 模型抽记忆。失败一律返回空：记忆是加分项，不能影响主流程。"""
    if not user_text or not user_text.strip():
        return []
    from langchain_core.messages import HumanMessage, SystemMessage

    prompt = (
        f"用户说：\n{user_text.strip()[:2000]}\n\n"
        f"助手回答（可能为空）：\n{(assistant_text or '').strip()[:2000]}\n"
    )
    try:
        response = await llm.ainvoke([
            SystemMessage(content=_EXTRACT_SYSTEM.format(max_items=max_items)),
            HumanMessage(content=prompt),
        ])
        text = response.content if isinstance(response.content, str) else str(response.content)
        items = _parse_json_array(text)
    except Exception as exc:  # noqa: BLE001
        logger.warning("记忆抽取失败（忽略本轮）：%s", exc)
        return []
    return items[:max(0, max_items)]


async def recall(query: str, user_id: str, store: VectorStore, embedder: Embedder,
                 config: MemoryConfig, notifier: BackendNotifier | None = None) -> list[dict]:
    if not query or not query.strip() or not user_id:
        return []
    collection = _collection(config)
    try:
        vector = await embedder.embed_one(query)
    except EmbeddingError as exc:
        logger.warning("记忆召回跳过：%s", exc)
        return []
    try:
        store.ensure_collection(collection, config.dim)
        hits = store.search(collection, vector, config.top_n, user_id)
    except Exception as exc:  # noqa: BLE001
        logger.warning("记忆召回失败（本轮无记忆）：%s", exc)
        return []

    memories: list[dict] = []
    for hit in hits:
        if hit.score < config.min_score:
            continue
        memories.append({
            "id": str((hit.payload or {}).get("memoryId") or hit.id),
            "kind": str((hit.payload or {}).get("kind") or FACT),
            "content": str((hit.payload or {}).get("content") or ""),
            "score": round(float(hit.score), 4),
        })
    if memories and notifier is not None:
        for memory in memories[:config.top_n]:
            await notifier.memory_hit(memory["id"])
    return memories


async def save(candidates: list[dict], user_id: str, session_id: str, run_id: str,
               store: VectorStore, embedder: Embedder, config: MemoryConfig,
               notifier: BackendNotifier | None = None) -> list[dict]:
    """去重后写入向量库，并把元数据回传 Java。返回真正保存的条目。"""
    if not candidates or not user_id:
        return []
    collection = _collection(config)
    store.ensure_collection(collection, config.dim)

    saved: list[dict] = []
    for candidate in candidates:
        content = str(candidate.get("content") or "").strip()
        if not content:
            continue
        try:
            vector = await embedder.embed_one(content)
        except EmbeddingError as exc:
            logger.warning("记忆写入跳过（embedding 失败）：%s", exc)
            continue
        # 去重：相似度高于阈值视为同一件事，保留旧的那条（旧的已经被召回验证过）
        try:
            existing = store.search(collection, vector, 1, user_id)
        except Exception:  # noqa: BLE001
            existing = []
        if existing and existing[0].score >= config.dup_threshold:
            logger.info("记忆重复已跳过：score=%.3f content=%s",
                        existing[0].score, content[:40])
            continue

        memory_id = ulid()
        created_at = datetime.now(timezone.utc).isoformat()
        store.upsert(collection, [{
            "id": point_id(memory_id),
            "vector": vector,
            "payload": {
                "userId": user_id,
                "memoryId": memory_id,
                "kind": str(candidate.get("kind") or FACT),
                "content": content,
                "active": True,
                "createdAt": created_at,
            },
        }])
        saved.append({"id": memory_id, "kind": str(candidate.get("kind") or FACT),
                      "content": content, "vectorId": point_id(memory_id)})

    if saved and notifier is not None:
        await notifier.memories({"userId": user_id, "sessionId": session_id,
                                 "runId": run_id, "items": saved})
    await consolidate(user_id, store, config, notifier)
    return saved


async def consolidate(user_id: str, store: VectorStore, config: MemoryConfig,
                      notifier: BackendNotifier | None = None) -> int:
    """超过上限时淘汰最久、最没被用过的记忆（向量侧删除；数据库行保留为历史）。

    M5-P3 起 pin 住的记忆不参与淘汰：pin 状态在数据库（用户点的），
    这里每次淘汰前向 backend 问一次。**问不到就整轮不淘汰**——
    "不确定哪些是用户钉住的"时删东西，是最坏的选择。
    """
    collection = _collection(config)
    try:
        total = store.count(collection, user_id)
    except Exception:  # noqa: BLE001
        return 0
    if total <= config.max_per_user:
        return 0

    pinned: set[str] | None = set()
    if notifier is not None:
        pinned = await notifier.pinned_memory_ids(user_id)
        if pinned is None:
            logger.warning("无法获知 pin 记忆，跳过本轮淘汰：user=%s 总数=%s", user_id, total)
            return 0
    try:
        hits = store.scroll(collection, user_id, min(total, config.max_per_user * 2))
    except Exception:  # noqa: BLE001
        return 0
    candidates = [hit for hit in hits
                  if str((hit.payload or {}).get("memoryId") or "") not in pinned]
    candidates.sort(key=lambda hit: str((hit.payload or {}).get("createdAt") or ""))
    excess = total - config.max_per_user
    victims = [hit.id for hit in candidates[:excess]]
    if victims:
        store.delete_ids(collection, victims)
        logger.info("记忆淘汰：user=%s 删除 %d 条（上限 %d，已排除 %d 条 pin）",
                    user_id, len(victims), config.max_per_user, len(pinned))
    return len(victims)
