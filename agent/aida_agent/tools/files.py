"""文件工具：read_file / write_file / edit_file / glob / list_dir。

与旧仓库（copy-to-AIDA/aida/tools/files.py）的差异：
- 不再用裸字符串返回，统一 ``ToolResult``，带 ok / truncated / bytes / error_code；
- read_file 增加二进制与超大文件保护（旧实现会把整个二进制当文本读进来）；
- 全量内容走 ``data``（落 tool_call.output），``preview`` 只放模型需要的部分。
"""

from __future__ import annotations

import glob as globlib
from pathlib import Path

from .. import config
from .encoding import looks_binary, read_text_smart
from .paths import home_dir, resolve_path
from .result import (
    ERR_BINARY,
    ERR_INVALID_ARGUMENT,
    ERR_NOT_FOUND,
    ERR_TOO_LARGE,
    ToolResult,
)


def read_file(path: str, limit: int | None = None, offset: int = 0) -> ToolResult:
    try:
        target = resolve_path(path)
    except (OSError, ValueError) as exc:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"路径无效：{exc}")

    if not target.exists():
        return ToolResult.failure(ERR_NOT_FOUND, f"文件不存在：{target}")
    if not target.is_file():
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"不是文件：{target}")

    try:
        size = target.stat().st_size
        if size > config.settings.max_read_bytes:
            return ToolResult.failure(
                ERR_TOO_LARGE,
                f"文件 {size} 字节，超过单次读取上限 {config.settings.max_read_bytes} 字节；"
                "请用 offset/limit 分段读取，或改用 bash 的 head/tail。",
            )
        raw = target.read_bytes()
    except OSError as exc:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"读取失败：{exc}")

    if looks_binary(raw):
        return ToolResult.failure(ERR_BINARY, f"{target} 是二进制文件，不支持按文本读取")

    text, encoding = read_text_smart(target)
    lines = text.splitlines()
    start = max(int(offset or 0), 0)
    window = lines[start:]
    truncated = False
    if limit is not None and int(limit) >= 0 and int(limit) < len(window):
        window = window[: int(limit)]
        truncated = True

    body = "\n".join(window)
    note = ""
    if start:
        note += f"[从第 {start + 1} 行开始，共 {len(lines)} 行] "
    if truncated:
        note += f"[仅显示前 {len(window)} 行，还有 {len(lines) - start - len(window)} 行] "
    preview = f"{note}\n{body}" if note else body
    return ToolResult.success(
        preview, data={"path": str(target), "encoding": encoding, "totalLines": len(lines)},
        truncated=truncated, bytes_=size,
    )


def write_file(path: str, content: str) -> ToolResult:
    try:
        target = resolve_path(path)
    except (OSError, ValueError) as exc:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"路径无效：{exc}")
    try:
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
    except OSError as exc:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"写入失败：{exc}")
    written = len(content.encode("utf-8"))
    return ToolResult.success(
        f"已写入 {len(content)} 字符（{written} 字节）到 {target}",
        data={"path": str(target), "bytes": written}, bytes_=written,
    )


def edit_file(path: str, old_text: str, new_text: str) -> ToolResult:
    if not old_text:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, "old_text 不能为空")
    try:
        target = resolve_path(path)
    except (OSError, ValueError) as exc:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"路径无效：{exc}")
    if not target.is_file():
        return ToolResult.failure(ERR_NOT_FOUND, f"文件不存在：{target}")

    try:
        text, codec = read_text_smart(target)
    except OSError as exc:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"读取失败：{exc}")

    occurrences = text.count(old_text)
    if occurrences == 0:
        return ToolResult.failure(
            ERR_NOT_FOUND,
            f"未在 {target} 中找到指定文本（{len(old_text)} 字符）；"
            "请先用 read_file 确认原文，注意缩进与空白。",
        )
    # 与原实现一致：只替换第一次出现，避免模型一次改多处导致不可预期
    updated = text.replace(old_text, new_text, 1)
    try:
        target.write_text(updated, encoding=codec)
    except OSError as exc:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"写回失败：{exc}")
    return ToolResult.success(
        f"已编辑 {target}（替换 1 处，原文件共 {occurrences} 处匹配）",
        data={"path": str(target), "occurrences": occurrences, "encoding": codec},
    )


def glob_files(pattern: str, limit: int = 200) -> ToolResult:
    if not pattern or not str(pattern).strip():
        return ToolResult.failure(ERR_INVALID_ARGUMENT, "pattern 不能为空")
    base = home_dir()
    try:
        matches = sorted({
            Path(match).resolve()
            for match in globlib.glob(str(base / str(pattern).strip()), recursive=True)
        })
    except (OSError, ValueError) as exc:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"匹配失败：{exc}")

    if not matches:
        return ToolResult.success(f"(无匹配：{base}\\{pattern})", data={"matches": []})

    shown = matches[:limit]
    preview = "\n".join(str(item) for item in shown)
    truncated = len(matches) > limit
    if truncated:
        preview += f"\n…[共 {len(matches)} 项，仅显示前 {limit} 项]"
    return ToolResult.success(
        preview, data={"matches": [str(i) for i in matches]}, truncated=truncated,
    )


def list_dir(path: str = ".", limit: int = 500) -> ToolResult:
    try:
        target = resolve_path(path or ".")
    except (OSError, ValueError) as exc:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"路径无效：{exc}")
    if not target.is_dir():
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"不是目录：{target}")

    try:
        entries = sorted(target.iterdir(), key=lambda p: (p.is_file(), p.name.lower()))
    except OSError as exc:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"列目录失败：{exc}")

    lines = [f"[目录] {target}"]
    for entry in entries[:limit]:
        try:
            if entry.is_dir():
                lines.append(f"  <目录> {entry.name}")
            else:
                lines.append(f"  {entry.stat().st_size:>12,}  {entry.name}")
        except OSError:
            lines.append(f"  <无法读取> {entry.name}")
    truncated = len(entries) > limit
    if truncated:
        lines.append(f"…[共 {len(entries)} 项，仅显示前 {limit} 项]")
    return ToolResult.success(
        "\n".join(lines), data={"path": str(target), "count": len(entries)}, truncated=truncated,
    )
