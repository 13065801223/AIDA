"""M0 回显流：证明 backend → agent → SSE 这条链路真的能逐字吐字。

刻意不接 LLM、不建图，M1 时由 LangGraph 的 astream_events 替换本模块。
"""

from __future__ import annotations

import asyncio
import logging
import time
from collections.abc import AsyncIterator

from .config import settings
from .ids import ulid
from .sse import (
    EVENT_MESSAGE_DELTA,
    EVENT_MESSAGE_END,
    EVENT_MESSAGE_START,
    EVENT_RUN_COMPLETED,
    frame,
)

logger = logging.getLogger(__name__)


async def stream_echo(run_id: str, text: str) -> AsyncIterator[str]:
    """逐字回显：每个字符间隔 settings.echo_char_delay_ms 毫秒。"""
    message_id = ulid()
    delay = max(0, settings.echo_char_delay_ms) / 1000.0
    started = time.monotonic()
    seq = 0
    emitted = 0

    seq += 1
    yield frame(seq, EVENT_MESSAGE_START, {"runId": run_id, "messageId": message_id, "role": "assistant"})

    for ch in settings.echo_text:
        if delay:
            await asyncio.sleep(delay)
        seq += 1
        emitted += 1
        yield frame(seq, EVENT_MESSAGE_DELTA, {"runId": run_id, "messageId": message_id, "delta": ch})

    seq += 1
    yield frame(
        seq,
        EVENT_MESSAGE_END,
        {
            "runId": run_id,
            "messageId": message_id,
            "finishReason": "stop",
            "usage": {"promptTokens": 0, "completionTokens": 0},
        },
    )

    seq += 1
    duration_ms = int((time.monotonic() - started) * 1000)
    yield frame(seq, EVENT_RUN_COMPLETED, {"runId": run_id, "durationMs": duration_ms, "chars": emitted})

    logger.info(
        "echo stream done: run_id=%s chars=%d duration_ms=%d input_len=%d",
        run_id,
        emitted,
        duration_ms,
        len(text),
    )
