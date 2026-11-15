"""图内事件出口。

节点之间不直接写 HTTP，而是把事件投进本 run 的 ``EventSink``，由 FastAPI 的
StreamingResponse 取走编码成 SSE。这样：
- 图逻辑与传输解耦，单测可以拿一个裸 sink 断言事件序列；
- 一次请求一个 sink，resume 时新建一个，天然不串流。
"""

from __future__ import annotations

import asyncio
import logging
from collections.abc import AsyncIterator
from typing import Any

logger = logging.getLogger(__name__)

# 消费端（网络写）跟不上时最多积压这么多事件；超出丢最旧的，避免把进程拖死
_DEFAULT_MAXSIZE = 2000


class EventSink:
    def __init__(self, maxsize: int = _DEFAULT_MAXSIZE):
        self._queue: asyncio.Queue[tuple[str, dict[str, Any]] | None] = asyncio.Queue(maxsize)
        self._closed = False
        self._dropped = 0

    # ------------------------------------------------------------------ 生产端

    def emit(self, event: str, data: dict[str, Any] | None = None) -> None:
        """同步投递（节点里不用 await，少一层错误处理）。"""
        if self._closed:
            return
        item = (event, data or {})
        try:
            self._queue.put_nowait(item)
        except asyncio.QueueFull:
            self._dropped += 1
            try:
                self._queue.get_nowait()  # 丢最旧的一条，给新事件让位
                self._queue.put_nowait(item)
            except (asyncio.QueueEmpty, asyncio.QueueFull):
                pass

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        try:
            self._queue.put_nowait(None)
        except asyncio.QueueFull:
            # 队列满时清一条再放哨兵，保证消费端一定能退出
            try:
                self._queue.get_nowait()
                self._queue.put_nowait(None)
            except (asyncio.QueueEmpty, asyncio.QueueFull):
                pass
        if self._dropped:
            logger.warning("事件队列溢出，丢弃 %d 条（消费者过慢）", self._dropped)

    # ------------------------------------------------------------------ 消费端

    @property
    def closed(self) -> bool:
        return self._closed

    async def stream(self) -> AsyncIterator[tuple[str, dict[str, Any]]]:
        while True:
            item = await self._queue.get()
            if item is None:
                return
            yield item
