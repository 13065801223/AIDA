"""SSE 帧编码（协议见 SPEC §5.2）。

帧格式固定为：`id: <seq>\nevent: <type>\ndata: <json>\n\n`
"""

from __future__ import annotations

import json
from typing import Any

# 与 Spring Boot 侧共用的一套事件名
EVENT_RUN_STARTED = "run.started"
EVENT_MESSAGE_START = "message.start"
EVENT_MESSAGE_DELTA = "message.delta"
EVENT_MESSAGE_END = "message.end"
EVENT_RUN_COMPLETED = "run.completed"
EVENT_RUN_FAILED = "run.failed"
EVENT_HEARTBEAT = "heartbeat"

SSE_MEDIA_TYPE = "text/event-stream"
SSE_HEADERS = {
    "Cache-Control": "no-cache, no-transform",
    "Connection": "keep-alive",
    # 关掉 nginx/反代的缓冲，否则逐字输出会被攒成一坨
    "X-Accel-Buffering": "no",
}


def frame(seq: int, event: str, data: dict[str, Any]) -> str:
    payload = json.dumps(data, ensure_ascii=False, separators=(",", ":"))
    return f"id: {seq}\nevent: {event}\ndata: {payload}\n\n"
