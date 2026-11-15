"""Windows 编码回退：UTF-8 → GBK → 替换符。

中文 Windows 上 cmd.exe / taskkill 的输出是 GBK（代码页 936），而开发环境
常设 ``PYTHONUTF8=1`` 会按 UTF-8 解码导致乱码。所有外部进程输出都走这里，
不在别处写 ``decode("utf-8")``。
"""

from __future__ import annotations

from pathlib import Path

# 顺序不可调换：先严格 UTF-8（现代工具链），失败退 GBK（系统命令），最后兜底。
_CODECS = ("utf-8", "gbk")


def decode_bytes(raw: bytes) -> str:
    """字节流 → 文本，永不抛异常。"""
    if not raw:
        return ""
    for codec in _CODECS:
        try:
            return raw.decode(codec)
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="replace")


def decode_text(raw: bytes) -> tuple[str, str]:
    """字节流 → (文本, 命中的编码)，供 edit_file 用原编码写回。"""
    for codec in _CODECS:
        try:
            return raw.decode(codec), codec
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="replace"), "utf-8"


def read_text_smart(path: Path) -> tuple[str, str]:
    return decode_text(path.read_bytes())


def looks_binary(raw: bytes) -> bool:
    """含 NUL 字节即视为二进制（与 git 的判定口径一致）。"""
    return b"\x00" in raw[:8192]
