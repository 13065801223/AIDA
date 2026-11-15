"""最小的内存版 Redis 客户端（只为测试 checkpointer 用）。

为什么不用 fakeredis：多一个依赖，而这里需要的接口只有 10 个。
为什么不用 InMemorySaver 测审批：它是 LangGraph 的实现，测了也证明不了
**我们自己的** Redis checkpointer 在 interrupt/resume 时存得对、取得回。
"""

from __future__ import annotations

import fnmatch
from typing import Any


class FakePipeline:
    def __init__(self, client: "FakeRedis"):
        self._client = client
        self._ops: list[tuple[str, tuple, dict]] = []

    def _queue(self, name: str, *args: Any, **kwargs: Any) -> "FakePipeline":
        self._ops.append((name, args, kwargs))
        return self

    def set(self, *args, **kwargs):
        return self._queue("set", *args, **kwargs)

    def zadd(self, *args, **kwargs):
        return self._queue("zadd", *args, **kwargs)

    def hset(self, *args, **kwargs):
        return self._queue("hset", *args, **kwargs)

    def expire(self, *args, **kwargs):
        return self._queue("expire", *args, **kwargs)

    async def execute(self) -> list[Any]:
        results = []
        for name, args, kwargs in self._ops:
            results.append(await getattr(self._client, name)(*args, **kwargs))
        self._ops.clear()
        return results


class FakeRedis:
    """按需实现 saver 用到的那一小撮命令；返回值尽量模仿 redis-py（bytes）。"""

    def __init__(self) -> None:
        self.strings: dict[str, bytes] = {}
        self.zsets: dict[str, dict[str, float]] = {}
        self.hashes: dict[str, dict[str, bytes]] = {}

    # ------------------------------------------------------------------ string

    async def get(self, key: str):
        return self.strings.get(key)

    async def set(self, key: str, value: Any, *args, **kwargs) -> bool:
        self.strings[key] = value.encode("utf-8") if isinstance(value, str) else value
        return True

    async def delete(self, *keys: str) -> int:
        removed = 0
        for key in keys:
            removed += 1 if self.strings.pop(key, None) is not None else 0
            removed += 1 if self.zsets.pop(key, None) is not None else 0
            removed += 1 if self.hashes.pop(key, None) is not None else 0
        return removed

    async def expire(self, key: str, ttl: int) -> bool:
        return True

    async def ping(self) -> bool:
        return True

    # ------------------------------------------------------------------ zset

    async def zadd(self, key: str, mapping: dict[str, float]) -> int:
        zset = self.zsets.setdefault(key, {})
        added = 0
        for member, score in mapping.items():
            if member not in zset:
                added += 1
            zset[member] = float(score)
        return added

    async def zrevrange(self, key: str, start: int, end: int) -> list[bytes]:
        ordered = sorted(self.zsets.get(key, {}).items(), key=lambda kv: (kv[1], kv[0]), reverse=True)
        members = [member for member, _ in ordered]
        if end == -1:
            window = members[start:]
        else:
            window = members[start:end + 1]
        return [m.encode("utf-8") for m in window]

    # ------------------------------------------------------------------ hash

    async def hset(self, key: str, field: str, value: Any) -> int:
        bucket = self.hashes.setdefault(key, {})
        existed = field in bucket
        bucket[field] = value.encode("utf-8") if isinstance(value, str) else value
        return 0 if existed else 1

    async def hget(self, key: str, field: str):
        return self.hashes.get(key, {}).get(field)

    async def hgetall(self, key: str) -> dict[bytes, bytes]:
        return {f.encode("utf-8"): v for f, v in self.hashes.get(key, {}).items()}

    # ------------------------------------------------------------------ 其他

    def pipeline(self) -> FakePipeline:
        return FakePipeline(self)

    async def scan_iter(self, match: str | None = None):
        keys = [*self.strings, *self.zsets, *self.hashes]
        for key in keys:
            if match is None or fnmatch.fnmatch(key, match):
                yield key.encode("utf-8")
