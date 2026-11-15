"""Redis checkpointer（自研，只用 KV + ZSET）。

为什么不用官方 ``langgraph-checkpoint-redis``：它依赖 RediSearch / RedisJSON 模块
（``FT.CREATE`` 建索引），而本项目的 Redis 是官方 ``redis:7.4-alpine``，没有这两个
模块。为了让「dev/server 用 Redis 做 checkpoint」这条要求成立，又不至于为了一个
checkpointer 去换中间件镜像，这里直接基于 ``BaseCheckpointSaver`` 实现一层纯 KV 存储：

    键结构（prefix 默认 aida:ckpt）
      {p}:ckpt:{thread}:{ns}:{checkpoint_id}   -> string(JSON) 一次快照
      {p}:idx:{thread}:{ns}                    -> zset(score=ts, member=ckpt_id) 索引
      {p}:writes:{thread}:{ns}:{ckpt_id}       -> hash(task_id -> JSON) 待写通道

设计取舍：
- 只做 async 接口（图全程 astream），同步方法显式抛 NotImplementedError，
  避免"看起来能用其实没实现"；
- 序列化用 LangGraph 自己的 serde，跨版本升级由它负责；
- 每次写顺带续 TTL，过期自动回收，不需要额外清理任务。
"""

from __future__ import annotations

import base64
import json
import logging
import time
from collections.abc import AsyncIterator, Iterator, Sequence
from typing import Any

from langgraph.checkpoint.base import (
    WRITES_IDX_MAP,
    BaseCheckpointSaver,
    ChannelVersions,
    Checkpoint,
    CheckpointMetadata,
    CheckpointTuple,
    get_checkpoint_id,
    get_checkpoint_metadata,
)

logger = logging.getLogger(__name__)


def _b64e(raw: bytes) -> str:
    return base64.b64encode(raw).decode("ascii")


def _b64d(text: str) -> bytes:
    return base64.b64decode(text.encode("ascii"))


def _text(value: Any) -> str:
    return value.decode() if isinstance(value, bytes) else str(value)


def _score(ts: Any) -> float:
    """LangGraph 1.x 的 checkpoint["ts"] 是 ISO-8601 字符串；zset 需要数字分数。"""
    if isinstance(ts, (int, float)):
        return float(ts)
    if isinstance(ts, str):
        try:
            from datetime import datetime

            return datetime.fromisoformat(ts).timestamp()
        except ValueError:
            return time.time()
    return time.time()


class RedisCheckpointSaver(BaseCheckpointSaver[str]):
    """纯 KV 的 LangGraph checkpointer（async only）。"""

    def __init__(self, client, prefix: str = "aida:ckpt", ttl_sec: int = 0):
        super().__init__()
        self._client = client
        self._prefix = prefix.rstrip(":")
        self._ttl = max(0, int(ttl_sec))

    # ------------------------------------------------------------------ 序列化

    def _dump(self, obj: Any) -> dict[str, str]:
        type_, payload = self.serde.dumps_typed(obj)
        return {"t": type_, "b": _b64e(payload)}

    def _load(self, blob: dict[str, str]) -> Any:
        return self.serde.loads_typed((blob["t"], _b64d(blob["b"])))

    # ------------------------------------------------------------------ 键

    def _ckpt_key(self, thread_id: str, ns: str, checkpoint_id: str) -> str:
        return f"{self._prefix}:ckpt:{thread_id}:{ns}:{checkpoint_id}"

    def _idx_key(self, thread_id: str, ns: str) -> str:
        return f"{self._prefix}:idx:{thread_id}:{ns}"

    def _writes_key(self, thread_id: str, ns: str, checkpoint_id: str) -> str:
        return f"{self._prefix}:writes:{thread_id}:{ns}:{checkpoint_id}"

    # ------------------------------------------------------------------ 读

    async def aget_tuple(self, config: dict) -> CheckpointTuple | None:
        configurable = config.get("configurable") or {}
        thread_id = configurable.get("thread_id")
        if not thread_id:
            return None
        ns = configurable.get("checkpoint_ns", "")
        checkpoint_id = get_checkpoint_id(config)

        if not checkpoint_id:
            latest = await self._client.zrevrange(self._idx_key(thread_id, ns), 0, 0)
            if not latest:
                return None
            checkpoint_id = _text(latest[0])

        raw = await self._client.get(self._ckpt_key(thread_id, ns, checkpoint_id))
        if raw is None:
            return None
        blob = json.loads(_text(raw))
        checkpoint = self._load(blob["ckpt"])
        metadata = self._load(blob["meta"])

        parent_id = blob.get("parent")
        parent_config = (
            {"configurable": {"thread_id": thread_id, "checkpoint_ns": ns, "checkpoint_id": parent_id}}
            if parent_id else None
        )
        return CheckpointTuple(
            config={"configurable": {"thread_id": thread_id, "checkpoint_ns": ns,
                                     "checkpoint_id": checkpoint_id}},
            checkpoint=checkpoint,
            metadata=metadata,
            parent_config=parent_config,
            pending_writes=await self._aload_writes(thread_id, ns, checkpoint_id),
        )

    async def _aload_writes(self, thread_id: str, ns: str, checkpoint_id: str):
        raw = await self._client.hgetall(self._writes_key(thread_id, ns, checkpoint_id))
        if not raw:
            return None
        items: list[tuple[int, str, str, str, Any]] = []
        for task_id_raw, payload in raw.items():
            task_id = _text(task_id_raw)
            entries = json.loads(_text(payload))
            for item in entries:
                items.append((int(item["idx"]), task_id, item.get("task_path", ""),
                              item["channel"], self._load(item["value"])))
        # LangGraph 期望顺序稳定；特殊通道用负数 idx 排在普通写入之前
        items.sort(key=lambda row: (row[2], row[1], row[0]))
        return [(task_id, channel, value) for _, task_id, _, channel, value in items] or None

    async def alist(self, config: dict | None, *, filter: dict | None = None,
                    before: dict | None = None, limit: int | None = None) -> AsyncIterator[CheckpointTuple]:
        configurable = (config or {}).get("configurable") or {}
        thread_id = configurable.get("thread_id")
        ns = configurable.get("checkpoint_ns", "")
        if not thread_id:
            return
        before_id = get_checkpoint_id(before) if before else None

        ids = await self._client.zrevrange(self._idx_key(thread_id, ns), 0, -1)
        emitted = 0
        for raw_id in ids:
            checkpoint_id = _text(raw_id)
            if before_id and checkpoint_id >= before_id:
                continue
            tuple_ = await self.aget_tuple({"configurable": {
                "thread_id": thread_id, "checkpoint_ns": ns, "checkpoint_id": checkpoint_id}})
            if tuple_ is None:
                continue
            yield tuple_
            emitted += 1
            if limit is not None and emitted >= limit:
                return

    # ------------------------------------------------------------------ 写

    async def aput(self, config: dict, checkpoint: Checkpoint, metadata: CheckpointMetadata,
                   new_versions: ChannelVersions) -> dict:
        configurable = config.get("configurable") or {}
        thread_id = configurable["thread_id"]
        ns = configurable.get("checkpoint_ns", "")
        parent_id = configurable.get("checkpoint_id")
        # Pregel 一定先给 checkpoint 分配好 id；这里不做二次生成，避免与 LangGraph 的
        # 版本链（parent -> child）对不上
        checkpoint_id = str(checkpoint["id"])

        score = _score(checkpoint.get("ts"))
        blob = {
            "v": checkpoint.get("v"),
            "ts": score,
            "parent": parent_id,
            "ckpt": self._dump(checkpoint),
            "meta": self._dump(get_checkpoint_metadata(config, metadata)),
        }
        ckpt_key = self._ckpt_key(thread_id, ns, checkpoint_id)
        pipe = self._client.pipeline()
        pipe.set(ckpt_key, json.dumps(blob))
        pipe.zadd(self._idx_key(thread_id, ns), {checkpoint_id: score})
        if self._ttl > 0:
            pipe.expire(ckpt_key, self._ttl)
            pipe.expire(self._idx_key(thread_id, ns), self._ttl)
        await pipe.execute()

        return {"configurable": {"thread_id": thread_id, "checkpoint_ns": ns,
                                 "checkpoint_id": checkpoint_id}}

    async def aput_writes(self, config: dict, writes: Sequence[tuple[str, Any]],
                          task_id: str, task_path: str = "") -> None:
        configurable = config.get("configurable") or {}
        thread_id = configurable["thread_id"]
        ns = configurable.get("checkpoint_ns", "")
        checkpoint_id = configurable["checkpoint_id"]
        key = self._writes_key(thread_id, ns, checkpoint_id)

        existing_raw = await self._client.hget(key, task_id)
        existing = json.loads(_text(existing_raw)) if existing_raw else []
        by_idx = {int(item["idx"]): item for item in existing}

        for idx, (channel, value) in enumerate(writes):
            # ERROR / INTERRUPT 等特殊通道有固定槽位，重试时必须覆盖而不是追加
            slot = WRITES_IDX_MAP.get(channel, idx)
            by_idx[slot] = {
                "idx": slot, "channel": channel, "task_path": task_path,
                "value": self._dump(value),
            }

        payload = json.dumps([by_idx[k] for k in sorted(by_idx)], ensure_ascii=False)
        pipe = self._client.pipeline()
        pipe.hset(key, task_id, payload)
        if self._ttl > 0:
            pipe.expire(key, self._ttl)
        await pipe.execute()

    async def adelete_thread(self, thread_id: str) -> None:
        # 业务侧会话软删不清理 checkpoint（要可恢复）；这里只给测试和手工运维留口子
        async for key in self._client.scan_iter(match=f"{self._prefix}:*:{thread_id}:*"):
            await self._client.delete(key)

    async def aclose(self) -> None:
        closer = getattr(self._client, "aclose", None)
        if closer is not None:
            await closer()

    # ------------------------------------------------------------------ 同步接口（刻意不实现）

    def get_tuple(self, config: dict) -> CheckpointTuple | None:
        raise NotImplementedError("RedisCheckpointSaver 只支持 async 接口（图全程 astream）")

    def list(self, config: dict | None, *, filter: dict | None = None, before: dict | None = None,
             limit: int | None = None) -> Iterator[CheckpointTuple]:
        raise NotImplementedError("RedisCheckpointSaver 只支持 async 接口")

    def put(self, config: dict, checkpoint: Checkpoint, metadata: CheckpointMetadata,
            new_versions: ChannelVersions) -> dict:
        raise NotImplementedError("RedisCheckpointSaver 只支持 async 接口")

    def put_writes(self, config: dict, writes: Sequence[tuple[str, Any]],
                   task_id: str, task_path: str = "") -> None:
        raise NotImplementedError("RedisCheckpointSaver 只支持 async 接口")
