"""工具注册表：schema 与处理器的单一装配点。

M1 工具集（11 个，全部只在本机执行）：
files: read_file / write_file / edit_file / glob / list_dir
shell: bash
clip:  clipboard_get / clipboard_set
apps:  open_app / close_app / system_info

约定：
- schema 用 OpenAI function-calling 格式（``{"type":"function","function":{...}}``），
  与 SPEC §3.4「只做 OpenAI 兼容」一致，不再出现 Anthropic 的 input_schema。
- 处理器统一 ``async (dict) -> ToolResult``；同步实现用 to_thread 丢到线程池，
  避免 bash/剪贴板的阻塞调用卡住事件循环（SSE 心跳会因此停摆）。
"""

from __future__ import annotations

import asyncio
from typing import Any, Awaitable, Callable

from . import apps, clipboard, files, shell
from .result import ERR_INVALID_ARGUMENT, ERR_INTERNAL, ToolResult

Handler = Callable[[dict[str, Any]], Awaitable[ToolResult]]


def _wrap(sync_fn: Callable[..., ToolResult]) -> Handler:
    """把一个同步工具函数包成 async，并把参数按关键字传入。"""

    async def handler(args: dict[str, Any]) -> ToolResult:
        try:
            return await asyncio.to_thread(lambda: sync_fn(**(args or {})))
        except TypeError as exc:
            return ToolResult.failure(ERR_INVALID_ARGUMENT, f"参数不匹配：{exc}")
        except Exception as exc:  # 工具内部已兜底，这里是最后一道
            return ToolResult.failure(ERR_INTERNAL, f"{type(exc).__name__}: {exc}")

    return handler


TOOL_SPECS: list[dict[str, Any]] = [
    {
        "type": "function",
        "function": {
            "name": "bash",
            "description": "执行 shell 命令。实际通过 cmd.exe 执行，请使用 cmd 语法；"
                           "需要 PowerShell 时用 `powershell -NoProfile -Command \"...\"` 包裹。",
            "parameters": {
                "type": "object",
                "properties": {
                    "command": {"type": "string", "description": "要执行的命令（cmd.exe 语法）"},
                },
                "required": ["command"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "read_file",
            "description": "读取文件内容（自动识别 UTF-8/GBK，二进制文件会被拒绝）。",
            "parameters": {
                "type": "object",
                "properties": {
                    "path": {"type": "string", "description": "绝对路径，或相对用户主目录的路径"},
                    "offset": {"type": "integer", "description": "从第几行开始（0 起）"},
                    "limit": {"type": "integer", "description": "最多读多少行"},
                },
                "required": ["path"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "write_file",
            "description": "写入文件（UTF-8，父目录不存在会自动创建，已存在则覆盖）。",
            "parameters": {
                "type": "object",
                "properties": {
                    "path": {"type": "string"},
                    "content": {"type": "string"},
                },
                "required": ["path", "content"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "edit_file",
            "description": "把文件中的一段精确文本替换一次（old_text 必须在文件中唯一匹配到）。",
            "parameters": {
                "type": "object",
                "properties": {
                    "path": {"type": "string"},
                    "old_text": {"type": "string"},
                    "new_text": {"type": "string"},
                },
                "required": ["path", "old_text", "new_text"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "glob",
            "description": "按模式查找文件，** 表示递归匹配（基于用户主目录）。",
            "parameters": {
                "type": "object",
                "properties": {"pattern": {"type": "string", "description": "如 Desktop/**/*.txt"}},
                "required": ["pattern"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "list_dir",
            "description": "列出目录内容（文件带字节大小，目录带标记）。",
            "parameters": {
                "type": "object",
                "properties": {"path": {"type": "string", "description": "缺省为用户主目录"}},
                "required": [],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "clipboard_get",
            "description": "读取当前剪贴板文本。",
            "parameters": {"type": "object", "properties": {}, "required": []},
        },
    },
    {
        "type": "function",
        "function": {
            "name": "clipboard_set",
            "description": "把文本写入剪贴板（上限 20000 字符）。",
            "parameters": {
                "type": "object",
                "properties": {"content": {"type": "string"}},
                "required": ["content"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "open_app",
            "description": "打开应用/文件/URL。支持软件名（notepad、idea64.exe）、完整路径或文件路径。",
            "parameters": {
                "type": "object",
                "properties": {
                    "name_or_path": {"type": "string", "description": "如 notepad、C:\\Windows\\notepad.exe"},
                },
                "required": ["name_or_path"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "close_app",
            "description": "结束进程（需用户确认）。支持进程名（notepad、idea64.exe）或 PID。",
            "parameters": {
                "type": "object",
                "properties": {"name_or_pid": {"type": "string"}},
                "required": ["name_or_pid"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "system_info",
            "description": "查询系统信息（主机名/系统版本/用户/主目录等）。",
            "parameters": {"type": "object", "properties": {}, "required": []},
        },
    },
]

HANDLERS: dict[str, Handler] = {
    "bash": _wrap(shell.run_bash),
    "read_file": _wrap(files.read_file),
    "write_file": _wrap(files.write_file),
    "edit_file": _wrap(files.edit_file),
    "glob": _wrap(files.glob_files),
    "list_dir": _wrap(files.list_dir),
    "clipboard_get": _wrap(clipboard.clipboard_get),
    "clipboard_set": _wrap(clipboard.clipboard_set),
    "open_app": _wrap(apps.open_app),
    "close_app": _wrap(apps.close_app),
    "system_info": _wrap(apps.system_info),
}

TOOL_NAMES: tuple[str, ...] = tuple(HANDLERS)


def tool_schemas() -> list[dict[str, Any]]:
    """OpenAI 兼容的工具清单（可直接喂给 ChatOpenAI.bind_tools）。"""
    return TOOL_SPECS


def has_tool(name: str) -> bool:
    return name in HANDLERS


async def execute_tool(name: str, args: dict[str, Any]) -> ToolResult:
    handler = HANDLERS.get(name)
    if handler is None:
        return ToolResult.failure(ERR_INVALID_ARGUMENT, f"未知工具：{name}")
    return await handler(args or {})
