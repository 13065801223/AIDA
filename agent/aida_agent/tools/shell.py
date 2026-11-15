"""bash 工具：Windows 下经 cmd.exe 执行（shell=True 语义）。

关键约束（任务卡）：
- 超时 120s（``AIDA_AGENT_BASH_TIMEOUT_SEC``）
- 无论正常结束、超时还是进程退出，都必须**杀掉整棵进程树**，否则 cmd.exe 死了
  子进程仍在跑，下一次调用会撞端口/撞文件锁
- 输出以字节捕获，再走 UTF-8 → GBK → 替换符解码（见 encoding.py）
"""

from __future__ import annotations

import atexit
import os
import signal
import subprocess
import threading

from .. import config
from .encoding import decode_bytes
from .paths import home_dir
from .result import ERR_EXEC_FAILED, ERR_TIMEOUT, ToolResult

_processes: set[subprocess.Popen] = set()
_lock = threading.RLock()


def _kill_tree(process: subprocess.Popen) -> None:
    """杀掉进程及其所有子进程（Windows 用 taskkill /T，POSIX 用 killpg）。"""
    if process.poll() is not None:
        return
    if os.name == "nt":
        try:
            subprocess.run(
                ["taskkill", "/F", "/T", "/PID", str(process.pid)],
                capture_output=True, timeout=10,
            )
        except (OSError, subprocess.SubprocessError):
            pass
        for stop in (process.terminate, process.kill):
            if process.poll() is not None:
                return
            try:
                stop()
            except OSError:
                return
        return

    try:
        os.killpg(process.pid, signal.SIGTERM)
        process.wait(timeout=0.5)
    except (ProcessLookupError, OSError, subprocess.TimeoutExpired):
        try:
            os.killpg(process.pid, getattr(signal, "SIGKILL", signal.SIGTERM))
        except (ProcessLookupError, OSError):
            pass


def _kill_all() -> None:
    """进程退出时兜底清理，避免留下孤儿命令。"""
    with _lock:
        pending = list(_processes)
    for process in pending:
        _kill_tree(process)


atexit.register(_kill_all)
if os.name != "nt":
    signal.signal(signal.SIGTERM, lambda *_: (_kill_all(), os._exit(143)))


def run_bash(command: str) -> ToolResult:
    if not isinstance(command, str) or not command.strip():
        return ToolResult.failure(ERR_EXEC_FAILED, "command 不能为空")

    timeout = config.settings.bash_timeout_sec
    process: subprocess.Popen | None = None
    try:
        kwargs = {} if os.name == "nt" else {"start_new_session": True}
        process = subprocess.Popen(
            command, shell=True, cwd=str(home_dir()),
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, **kwargs,
        )
        with _lock:
            _processes.add(process)

        timed_out = False
        try:
            stdout, stderr = process.communicate(timeout=timeout)
        except subprocess.TimeoutExpired:
            timed_out = True
            _kill_tree(process)
            try:
                stdout, stderr = process.communicate(timeout=5)
            except subprocess.TimeoutExpired:
                stdout, stderr = b"", b""

        output = (decode_bytes(stdout) + decode_bytes(stderr)).strip()
        exit_code = process.returncode

        if timed_out:
            tail = "\n已捕获输出：\n" + output if output else "\n无输出"
            return ToolResult.failure(
                ERR_TIMEOUT,
                f"命令超时（{timeout}s），已强制结束进程树。{tail}",
            )

        limit = config.settings.model_preview_chars
        truncated = len(output) > limit
        body = output[:limit] if truncated else output
        if truncated:
            body += f"\n…[输出已截断，共 {len(output)} 字符]"
        if exit_code not in (0, None):
            body = f"命令退出码 {exit_code}\n{body or '(无输出)'}"
            return ToolResult.failure(
                ERR_EXEC_FAILED, body,
                data={"exitCode": exit_code, "truncated": truncated},
            )
        return ToolResult.success(
            body or "(无输出)", data={"exitCode": exit_code},
            truncated=truncated, bytes_=len(output.encode("utf-8")),
        )
    except OSError as exc:
        return ToolResult.failure(ERR_EXEC_FAILED, f"无法执行命令：{type(exc).__name__}: {exc}")
    finally:
        if process is not None:
            _kill_tree(process)
            with _lock:
                _processes.discard(process)
