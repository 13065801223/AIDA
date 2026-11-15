"""工具入参摘要：审批单与执行之间的绑定凭证（SPEC §8.2 三元组之一）。

**只在 Python 侧计算与比对**：Java 把它当不透明字符串原样存进
``approval_request.input_digest``，恢复审批时原样回传，agent 重新计算一次
当前待执行入参的摘要并与此比对。这样"批 A 执行 B"会判 APPROVAL_MISMATCH，
且不需要跨语言复刻同一套 JSON 规范化规则。
"""

from __future__ import annotations

import hashlib
import json
from typing import Any


def input_digest(payload: dict[str, Any] | None) -> str:
    canonical = json.dumps(payload or {}, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
    return "sha256:" + hashlib.sha256(canonical.encode("utf-8")).hexdigest()
