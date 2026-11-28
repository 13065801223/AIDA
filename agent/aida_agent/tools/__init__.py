"""工具注册表：schema 与处理器的单一装配点。

M1 工具集（11 个，全部只在本机执行）：
files: read_file / write_file / edit_file / glob / list_dir
shell: bash
clip:  clipboard_get / clipboard_set
apps:  open_app / close_app / system_info

M2 新增（9 个）：
todo:    todo_write（只改图 state，不进 HANDLERS）
shell:   bash_output（后台任务按偏移量拉输出）
browser: browser_open / browser_goto / browser_click / browser_fill /
         browser_screenshot / browser_extract / browser_close

M5 新增：
skill:   load_skill（读 skills/<name>/SKILL.md 全文）
mcp:     外部 MCP server 暴露的工具，名字统一 ``mcp__<server>__<tool>``，
         schema 由 server 的 tools/list 动态生成（见 aida_agent/mcp）

约定：
- schema 用 OpenAI function-calling 格式（``{"type":"function","function":{...}}``），
  与 SPEC §3.4「只做 OpenAI 兼容」一致，不再出现 Anthropic 的 input_schema。
- 处理器统一 ``async (dict) -> ToolResult``；同步实现用 to_thread 丢到线程池，
  避免 bash/剪贴板的阻塞调用卡住事件循环（SSE 心跳会因此停摆）。
- **``mcp`` 只在函数内部延迟导入**：``mcp.tool`` 依赖 ``tools.result``，包级互相
  import 会得到半个模块（循环导入）。延迟导入把这条边断开，代价是一次 dict 查找。
"""

from __future__ import annotations

import asyncio
from typing import Any, Awaitable, Callable

from . import apps, browser, clipboard, files, shell, skill, todo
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


def _async(async_fn: Callable[..., Awaitable[ToolResult]]) -> Handler:
    """把一个 async 工具函数包成 handler，并把参数按关键字传入。"""

    async def handler(args: dict[str, Any]) -> ToolResult:
        try:
            return await async_fn(**(args or {}))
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
                           "需要 PowerShell 时用 `powershell -NoProfile -Command \"...\"` 包裹。"
                           "长命令（如构建、下载）用 run_in_background=true 后台跑，再用 bash_output 拉输出；"
                           "前台超过 30 秒也会自动转后台并把任务号返回给你。",
            "parameters": {
                "type": "object",
                "properties": {
                    "command": {"type": "string", "description": "要执行的命令（cmd.exe 语法）"},
                    "run_in_background": {
                        "type": "boolean",
                        "description": "是否后台运行（默认 false）。预计超过 30 秒的命令请置 true",
                    },
                },
                "required": ["command"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "bash_output",
            "description": "拉取后台命令的输出。返回本次窗口内的文本与状态；按 offset 递增可以看后续输出。",
            "parameters": {
                "type": "object",
                "properties": {
                    "task_id": {"type": "string", "description": "bash 返回的 bgTaskId，如 bg18f2a3c401"},
                    "max_chars": {"type": "integer", "description": "本次最多返回多少字符（默认 8000）"},
                    "offset": {"type": "integer", "description": "从第几个字符开始（默认 0）"},
                },
                "required": ["task_id"],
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
    todo.SPEC,
    {
        "type": "function",
        "function": {
            "name": "browser_open",
            "description": "打开浏览器并访问页面（首次使用会自动下载 Chromium，登录态保存在用户数据目录）。",
            "parameters": {
                "type": "object",
                "properties": {"url": {"type": "string", "description": "完整 URL，含 https://"}},
                "required": ["url"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "browser_goto",
            "description": "在当前浏览器里跳转到另一个页面（保留登录态）。",
            "parameters": {
                "type": "object",
                "properties": {"url": {"type": "string"}},
                "required": ["url"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "browser_click",
            "description": "点击页面元素（CSS 选择器或 Playwright 文本选择器，如 text=登录）。可能触发提交，需用户确认。",
            "parameters": {
                "type": "object",
                "properties": {"selector": {"type": "string"}},
                "required": ["selector"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "browser_fill",
            "description": "填写输入框（内容不回显，适合账号密码）。需用户确认。",
            "parameters": {
                "type": "object",
                "properties": {
                    "selector": {"type": "string"},
                    "value": {"type": "string"},
                },
                "required": ["selector", "value"],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "browser_screenshot",
            "description": "整页截图，返回本地文件路径。",
            "parameters": {
                "type": "object",
                "properties": {"path": {"type": "string", "description": "可选；默认落数据目录 screenshots/"}},
                "required": [],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "browser_extract",
            "description": "取页面正文或指定元素的文本（默认 body）。",
            "parameters": {
                "type": "object",
                "properties": {
                    "selector": {"type": "string", "description": "缺省为 body"},
                    "max_chars": {"type": "integer"},
                },
                "required": [],
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "browser_close",
            "description": "关闭浏览器（下次 browser_open 会重新打开并复用登录态）。",
            "parameters": {"type": "object", "properties": {}, "required": []},
        },
    },
    skill.SPEC,
]

HANDLERS: dict[str, Handler] = {
    "bash": _wrap(shell.run_bash),
    "bash_output": _wrap(shell.read_output),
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
    "browser_open": _async(browser.browser_open),
    "browser_goto": _async(browser.browser_goto),
    "browser_click": _async(browser.browser_click),
    "browser_fill": _async(browser.browser_fill),
    "browser_screenshot": _async(browser.browser_screenshot),
    "browser_extract": _async(browser.browser_extract),
    "browser_close": _async(browser.browser_close),
}

# 不执行 IO 的"状态工具"：由 tools 节点直接处理（清单只改 state 与发事件）。
# 它们仍然参与权限判定（Java ToolPolicy 登记为 ALLOW），只是没有 handler。
STATE_TOOLS: frozenset[str] = frozenset({
    todo.SPEC["function"]["name"],
    # load_skill 要读本轮 state（预加载的技能）与 conf（backend 客户端），只能由节点处理
    skill.SPEC["function"]["name"],
})

TOOL_NAMES: tuple[str, ...] = tuple(HANDLERS) + tuple(STATE_TOOLS)


def tool_schemas() -> list[dict[str, Any]]:
    """OpenAI 兼容的工具清单（可直接喂给 ChatOpenAI.bind_tools）。

    内置工具 + 已就绪的 MCP 工具。MCP 未就绪时只是"少了几个工具"，
    不会让 bind_tools 失败——这是 MCP 故障不影响主链路的落点。
    """
    schemas = list(TOOL_SPECS)
    try:
        from .. import mcp

        schemas.extend(mcp.tool_schemas())
    except Exception as exc:  # noqa: BLE001 - 外部能力不能拖垮工具装配
        import logging

        logging.getLogger(__name__).warning("MCP 工具清单装配失败（忽略）：%s", exc)
    return schemas


def has_tool(name: str) -> bool:
    if name in HANDLERS or name in STATE_TOOLS:
        return True
    from .. import mcp

    return mcp.has_tool(name)


def is_state_tool(name: str) -> bool:
    return name in STATE_TOOLS


async def execute_tool(name: str, args: dict[str, Any]) -> ToolResult:
    if is_state_tool(name):
        # 走到这里说明节点没拦截：这属于代码缺陷，不能静默成功
        return ToolResult.failure(ERR_INTERNAL, f"状态工具 {name} 必须由图节点处理")
    handler = HANDLERS.get(name)
    if handler is not None:
        return await handler(args or {})
    from .. import mcp

    if mcp.has_tool(name):
        # MCP 工具与内置工具同构：同样的入参、同样的 ToolResult、同样的权限判定
        return await mcp.call(name, args or {})
    return ToolResult.failure(ERR_INVALID_ARGUMENT, f"未知工具：{name}")
