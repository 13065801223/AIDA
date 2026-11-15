"""剪贴板工具：通过 PowerShell 的 Get/Set-Clipboard。

编码策略（沿用旧仓库踩过的坑）：
- set：内容先 Base64(UTF-8)，在 PowerShell 内解码后写入，绕开引号/代码页；
- get：先把控制台输出编码设成 UTF-8，Python 侧按 UTF-8 解。
"""

from __future__ import annotations

import base64
import os
import subprocess

from .. import config
from ..config import settings
from .result import ERR_EXEC_FAILED, ERR_TOO_LARGE, ERR_UNSUPPORTED, ToolResult

# Base64 后命令行长度受 CreateProcess ~32k 限制，留出余量
MAX_SET_LENGTH = 20000


def _powershell(command: str, timeout: int = 15) -> tuple[int, str]:
    result = subprocess.run(
        ["powershell", "-NoProfile", "-NonInteractive", "-Command", command],
        capture_output=True, text=True, encoding="utf-8", errors="replace",
        timeout=timeout,
    )
    return result.returncode, (result.stdout + result.stderr).strip()


def clipboard_get() -> ToolResult:
    if os.name != "nt":
        return ToolResult.failure(ERR_UNSUPPORTED, "剪贴板工具仅支持 Windows")
    try:
        code, output = _powershell(
            "[Console]::OutputEncoding=[Text.Encoding]::UTF8; Get-Clipboard")
    except subprocess.TimeoutExpired:
        return ToolResult.failure(ERR_EXEC_FAILED, "读取剪贴板超时")
    except OSError as exc:
        return ToolResult.failure(ERR_EXEC_FAILED, f"无法启动 PowerShell：{exc}")

    if code != 0:
        return ToolResult.failure(ERR_EXEC_FAILED, f"Get-Clipboard 失败（退出码 {code}）：{output}")

    limit = settings.model_preview_chars
    truncated = len(output) > limit
    body = output[:limit] if truncated else output
    return ToolResult.success(
        body or "(剪贴板为空)", data={"length": len(output)},
        truncated=truncated, bytes_=len(output.encode("utf-8")),
    )


def clipboard_set(content: str) -> ToolResult:
    if os.name != "nt":
        return ToolResult.failure(ERR_UNSUPPORTED, "剪贴板工具仅支持 Windows")
    if not isinstance(content, str):
        return ToolResult.failure(ERR_EXEC_FAILED, "content 必须是字符串")
    if len(content) > MAX_SET_LENGTH:
        return ToolResult.failure(
            ERR_TOO_LARGE,
            f"内容过长（{len(content)} 字符 > 上限 {MAX_SET_LENGTH}），请改用 write_file 写文件",
        )
    try:
        b64 = base64.b64encode(content.encode("utf-8")).decode("ascii")
        code, output = _powershell(
            "Set-Clipboard -Value ([Text.Encoding]::UTF8.GetString("
            f"[Convert]::FromBase64String('{b64}')))")
    except subprocess.TimeoutExpired:
        return ToolResult.failure(ERR_EXEC_FAILED, "写入剪贴板超时")
    except OSError as exc:
        return ToolResult.failure(ERR_EXEC_FAILED, f"无法启动 PowerShell：{exc}")

    if code != 0:
        return ToolResult.failure(ERR_EXEC_FAILED, f"Set-Clipboard 失败（退出码 {code}）：{output}")
    return ToolResult.success(
        f"已写入剪贴板（{len(content)} 字符）",
        data={"length": len(content)}, bytes_=len(content.encode("utf-8")),
    )


__all__ = ["clipboard_get", "clipboard_set", "MAX_SET_LENGTH", "config"]
