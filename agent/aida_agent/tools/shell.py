"""bash 工具：Windows 下经 cmd.exe 执行（shell=True 语义）。

关键约束（任务卡）：
- 超时 120s（``AIDA_AGENT_BASH_TIMEOUT_SEC``）
- 无论正常结束、超时还是进程退出，都必须**杀掉整棵进程树**，否则 cmd.exe 死了
  子进程仍在跑，下一次调用会撞端口/撞文件锁
- 输出以字节捕获，再走 UTF-8 → GBK → 替换符解码（见 encoding.py）

M2 起还承担"后台跑"：命令统一由 ``bg`` 模块启动（输出写文件，不用管道），
前台只是"启动后等一段时间"：

- ``run_in_background=true``：立刻返回任务号；
- 前台超过 ``AIDA_AGENT_AUTO_BACKGROUND_SEC``（默认 30s）：不杀，转后台，
  把任务号交给模型，让它用 ``bash_output`` 拉后续输出。

后台任务不会被"超时"杀掉——超时语义只对前台生效；要停后台任务得显式结束进程。
"""

from __future__ import annotations

from .. import config, sandbox
from . import bg
from .result import ERR_EXEC_FAILED, ERR_SANDBOX, ERR_TIMEOUT, ToolResult


def run_bash(command: str, run_in_background: bool = False) -> ToolResult:
    if not isinstance(command, str) or not command.strip():
        return ToolResult.failure(ERR_EXEC_FAILED, "command 不能为空")

    if bg.running_count() >= max(1, config.settings.bg_max_running):
        return ToolResult.failure(
            ERR_EXEC_FAILED,
            f"后台任务已达上限（{config.settings.bg_max_running} 个）。"
            "请先用 bash_output 确认已完成的任务，或等它们结束。",
        )

    try:
        task = bg.start(command)
    except sandbox.SandboxUnavailable as exc:
        # fail-closed：宁可不执行，也不把一条没约束的命令放出去
        return ToolResult.failure(
            ERR_SANDBOX,
            f"沙箱不可用，已拒绝执行：{exc}。"
            "需要临时放开可设置 AIDA_AGENT_SANDBOX_FAIL_CLOSED=false 或 AIDA_AGENT_SANDBOX_MODE=off。",
            data={"sandbox": sandbox.describe("bash")},
        )
    except OSError as exc:
        return ToolResult.failure(ERR_EXEC_FAILED, f"无法启动命令：{type(exc).__name__}: {exc}")

    if run_in_background:
        return _background_notice(task, "已按要求在后台启动")

    timeout = max(1, config.settings.bash_timeout_sec)
    auto_bg = max(0, config.settings.auto_background_sec)
    wait_for = min(timeout, auto_bg) if auto_bg else timeout
    finished = bg.wait(task, wait_for)

    if not finished and auto_bg and auto_bg < timeout:
        return _background_notice(
            task, f"命令超过 {wait_for}s 仍在运行，已自动转入后台")

    text, total, _ = bg.output(task.id, config.settings.model_preview_chars) or ("", 0, False)
    if not finished:
        bg.kill(task.id)
        tail = f"\n已捕获输出：\n{text}" if text else "\n无输出"
        return ToolResult.failure(
            ERR_TIMEOUT,
            f"命令超时（{timeout}s），已强制结束进程树。{tail}",
        )

    exit_code = task.exit_code
    truncated = len(text) > config.settings.model_preview_chars
    body = text
    if truncated:
        body += f"\n…[输出已截断，共 {total} 字符]"
    blocked = sandbox.kill_reason(task.process)
    if blocked:
        # 被沙箱终止：这不是"命令写错了"，而是"系统按住了它"，两句话必须能分开
        return ToolResult.failure(
            ERR_SANDBOX,
            f"命令被沙箱终止：{blocked}。\n{body or '(无输出)'}",
            data={"exitCode": exit_code, "truncated": truncated, "bgTaskId": task.id,
                  "sandboxReason": blocked, "sandbox": sandbox.describe("bash")},
        )
    if sandbox.memory_ceiling_hit(task.process) and exit_code not in (0, None):
        # 分配被作业上限按住 → 进程多半死于 MemoryError；这跟"命令写错了"不是一回事
        limit_mb = sandbox.limits_for("bash").memory_mb
        return ToolResult.failure(
            ERR_SANDBOX,
            f"命令触到内存预算（{limit_mb} MB）后被终止，AIDA 主进程未受影响。\n"
            f"{body or '(无输出)'}",
            data={"exitCode": exit_code, "bgTaskId": task.id,
                  "sandboxReason": f"内存达到上限 {limit_mb} MB", "sandbox": sandbox.describe("bash")},
        )
    if exit_code not in (0, None):
        body = f"命令退出码 {exit_code}\n{body or '(无输出)'}"
        return ToolResult.failure(
            ERR_EXEC_FAILED, body,
            data={"exitCode": exit_code, "truncated": truncated, "bgTaskId": task.id},
        )
    return ToolResult.success(
        body or "(无输出)", data={"exitCode": exit_code, "bgTaskId": task.id},
        truncated=truncated, bytes_=len(text.encode("utf-8")),
    )


def _background_notice(task: bg.BgTask, reason: str) -> ToolResult:
    preview = (f"{reason}：任务号 {task.id}，命令 `{task.command}`。\n"
               f"用 bash_output(task_id=\"{task.id}\") 拉取输出；"
               f"需要看全部输出时用 offset 递增。不要重复启动同一条命令。")
    return ToolResult.success(preview, data={
        # mode 是给图节点看的：只有"新起的后台任务"才发 bg.start，
        # bash_output 的结果里也带 status=RUNNING，不能拿 status 当判据
        "mode": "background",
        "bgTaskId": task.id, "status": task.status, "command": task.command,
        "logPath": str(task.log_path),
    })


def read_output(task_id: str, max_chars: int = 0, offset: int = 0) -> ToolResult:
    """``bash_output`` 的实现：按偏移量拉取后台任务输出。"""
    if not isinstance(task_id, str) or not task_id.strip():
        return ToolResult.failure(ERR_EXEC_FAILED, "task_id 不能为空")
    result = bg.output(task_id.strip(), max_chars, offset)
    if result is None:
        known = ", ".join(item["id"] for item in bg.list_tasks()[:5]) or "(无)"
        return ToolResult.failure(
            ERR_EXEC_FAILED,
            f"找不到后台任务 {task_id}。当前已知任务：{known}。"
            "任务号只在 agent 进程存活期间有效。",
        )
    text, total, truncated = result
    task = bg.get(task_id.strip())
    status = task.status if task else "UNKNOWN"
    exit_code = task.exit_code if task else None
    duration = task.duration_ms() if task else 0
    start = max(0, offset)
    head = f"任务 {task_id}：{status}"
    if exit_code is not None:
        head += f"（退出码 {exit_code}）"
    head += f"，已运行 {duration}ms，输出共 {total} 字符。"
    if truncated:
        head += f"\n本次返回第 {start}–{start + len(text)} 字符，还有后续（offset={start + len(text)}）。"
    body_text = text.strip()
    if not body_text and total > 0 and start >= total:
        # offset 越过末尾：这不是"没有输出"，要明确告诉模型往回读
        body_text = f"（已到输出末尾，共 {total} 字符；offset={start} 超出范围）"
    body = f"{head}\n\n{body_text or '(暂无输出)'}"
    return ToolResult.success(body, data={
        "bgTaskId": task_id, "status": status, "exitCode": exit_code,
        "totalChars": total, "offset": start, "truncated": truncated,
    }, truncated=truncated)
