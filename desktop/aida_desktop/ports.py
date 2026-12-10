"""端口分配：只探测 127.0.0.1，从不写死端口号（RUN.md §2）。

桌面版是单机单用户：端口冲突几乎只发生在"AIDA 已经在跑"或"开发机同时开了 dev 后端"，
所以策略是"从首选值开始向上找第一个能绑定的端口"，不做动态端口（动态端口会让
书签/调试地址每次变化，排障成本更高）。
"""

from __future__ import annotations

import socket


def is_free(port: int, host: str = "127.0.0.1") -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind((host, port))
            return True
        except OSError:
            return False


def pick(preferred: int, host: str = "127.0.0.1", attempts: int = 40) -> int:
    for offset in range(attempts):
        candidate = preferred + offset
        if candidate > 65535:
            break
        if is_free(candidate, host):
            return candidate
    raise RuntimeError(f"{host} 上找不到可用端口（从 {preferred} 起试了 {attempts} 个）")
