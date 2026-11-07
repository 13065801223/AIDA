"""ID 生成：与 Java 侧一致的 ULID（26 字符 Crockford Base32）。

两边同算法是为了让 runId / messageId 在日志里可以直接按时间排序比对；
长度固定 26，正好对上库里 VARCHAR(26) 的主键约束，不要加业务前缀。
"""

from __future__ import annotations

import os
import time

_ENCODING = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


def ulid() -> str:
    """48bit 毫秒时间戳 + 80bit 随机，共 26 字符。"""
    chars = ["0"] * 10
    value = int(time.time() * 1000)
    for i in range(9, -1, -1):
        chars[i] = _ENCODING[value & 0x1F]
        value >>= 5

    rand = os.urandom(16)
    chars.extend(_ENCODING[b & 0x1F] for b in rand)
    return "".join(chars[:26])
