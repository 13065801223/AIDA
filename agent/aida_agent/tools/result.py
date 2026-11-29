"""工具统一返回约定（SPEC §7.4）。

``ToolResult(ok, data, preview, truncated, bytes, error_code)``

- ``preview`` 是回给模型的文本，**永远人类可读**，按模型侧上限截断；
- ``data`` 是结构化结果，落 ``tool_call.output`` 与前端工具卡片；
- ``bytes`` 记真实字节数，用于成本/体积观测（截断不影响它）。

约定：工具本身**不抛异常**。任何失败都转成 ``ok=False`` + ``error_code``，
让模型能读到失败原因并自行改口，而不是把图打挂。
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from typing import Any

# 工具错误码（回给模型的文本里带出来，便于模型区分"重试"还是"改道"）
ERR_INVALID_ARGUMENT = "INVALID_ARGUMENT"
ERR_NOT_FOUND = "NOT_FOUND"
ERR_PERMISSION = "PERMISSION_DENIED"
ERR_TIMEOUT = "TIMEOUT"
ERR_TOO_LARGE = "TOO_LARGE"
ERR_BINARY = "BINARY_FILE"
ERR_EXEC_FAILED = "EXEC_FAILED"
ERR_UNSUPPORTED = "UNSUPPORTED"
ERR_INTERNAL = "INTERNAL"
# 沙箱拒绝了这次执行（资源越限 / 沙箱不可用且 fail-closed）
ERR_SANDBOX = "SANDBOX_BLOCKED"


@dataclass(slots=True)
class ToolResult:
    ok: bool
    preview: str
    data: Any = None
    truncated: bool = False
    bytes: int = 0
    error_code: str | None = None
    extra: dict[str, Any] = field(default_factory=dict)

    # ---------------------------------------------------------------- 构造入口

    @classmethod
    def success(cls, preview: str, data: Any = None, *, truncated: bool = False,
                bytes_: int | None = None, **extra: Any) -> "ToolResult":
        return cls(
            ok=True,
            preview=preview,
            data=data,
            truncated=truncated,
            bytes=bytes_ if bytes_ is not None else _size_of(preview),
            extra=extra,
        )

    @classmethod
    def failure(cls, error_code: str, message: str, data: Any = None) -> "ToolResult":
        return cls(ok=False, preview=message, data=data, bytes=_size_of(message),
                   error_code=error_code)

    # ---------------------------------------------------------------- 出口格式

    def for_model(self, limit: int | None = None) -> str:
        """回给模型的文本；按上限截断并明确告知被截断。"""
        text = self.preview if self.preview else ("(无输出)" if self.ok else "(无错误信息)")
        if limit is not None and len(text) > limit:
            return f"{text[:limit]}\n…[已截断，原长 {len(text)} 字符]"
        return text

    def to_payload(self) -> dict[str, Any]:
        """落库 / 推事件用的精简结构（不含全量 data）。"""
        return {
            "ok": self.ok,
            "preview": self.preview,
            "truncated": self.truncated,
            "bytes": self.bytes,
            "errorCode": self.error_code,
            **({"extra": self.extra} if self.extra else {}),
        }

    def dump(self) -> str:
        """完整结果（落 tool_call.output，LONGTEXT），非人类阅读路径。"""
        try:
            return json.dumps(
                {
                    "ok": self.ok,
                    "preview": self.preview,
                    "data": self.data,
                    "truncated": self.truncated,
                    "bytes": self.bytes,
                    "errorCode": self.error_code,
                },
                ensure_ascii=False,
                default=str,
            )
        except (TypeError, ValueError):
            return self.preview


def _size_of(text: str) -> int:
    return len(text.encode("utf-8"))
