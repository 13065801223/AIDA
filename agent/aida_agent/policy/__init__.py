"""只读规则副本（SPEC §8.4）。

对外只暴露两件事：
- ``floor_deny(tool, input)``：灾难性命令的本地硬拒绝兜底（只能收紧）；
- ``estimate_level(tool, input)``：``tool.start`` 的初始级别，供 UI 占位。

真正的 ALLOW / CONFIRM / DENY 由 Java ``PermissionEngine.decide()`` 给出，
agent 拿到判定后一律以 Java 为准（不覆盖、不放宽）。
"""

from __future__ import annotations

from pathlib import Path

from ..tools.paths import home_dir
from .builtin import (
    ALLOW,
    CONFIRM,
    DENY,
    ORDER,
    classify_bash,
    classify_write_path,
    estimate_level,
    floor_deny,
)


def home() -> Path:
    """旧规则里用 config.HOME_DIR；这里统一走工具层的 home_dir()。"""
    return home_dir()


def worse(a: str, b: str) -> str:
    """取两个级别里更严格的那个（收紧用）。"""
    return a if ORDER.get(a, 1) >= ORDER.get(b, 1) else b


__all__ = [
    "ALLOW", "CONFIRM", "DENY", "ORDER",
    "classify_bash", "classify_write_path", "estimate_level", "floor_deny", "worse", "home",
]
