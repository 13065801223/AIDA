"""后台命令：启动、等待、拉取输出。

为什么要一个独立模块而不是在 ``shell.py`` 里加分支：

- 后台进程的生命周期**长于一次 run**（run 结束后它还在跑），必须有进程级注册表，
  不能挂在某个 run 的 state 或 sink 上；
- 输出直接写文件而不是管道。管道有 64KB 缓冲，父进程不读就会把子进程堵死——
  M2 之前 ``communicate()`` 一次性读完所以没暴露，一旦"后台跑着、前台不读"，
  管道立刻成为死锁点。写文件没有这个问题，也天然支持"按偏移量拉取"。

``bash`` 的两种用法共用同一条执行路径：前台只是"启动后等一会儿"，
等不到就留在后台并把任务号交还给模型。这样不会出现"前台一套实现、后台另一套"
导致行为分叉。
"""

from __future__ import annotations

import atexit
import logging
import os
import subprocess
import threading
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from .. import config, sandbox
from .encoding import decode_bytes
from .paths import home_dir

logger = logging.getLogger(__name__)

RUNNING = "RUNNING"
COMPLETED = "COMPLETED"
FAILED = "FAILED"
KILLED = "KILLED"

# 单个日志文件最多读这么多字节（从尾部读），避免把内存打满
_MAX_READ_BYTES = 2_000_000
# 已完成任务保留多少个（超出丢最老的，只影响列表展示，不影响文件）
_MAX_FINISHED = 50


def data_dir() -> Path:
    path = Path(config.settings.data_dir).expanduser()
    if not path.is_absolute():
        path = Path.cwd() / path
    path.mkdir(parents=True, exist_ok=True)
    return path


def _log_dir() -> Path:
    path = data_dir() / "bg"
    path.mkdir(parents=True, exist_ok=True)
    return path


@dataclass
class BgTask:
    id: str
    command: str
    run_id: str
    # 沙箱开启时是 sandbox.SandboxedProcess，关闭时是 subprocess.Popen；
    # 两者只需要 poll/wait/kill/pid 这几个方法（见 sandbox 模块的说明）
    process: Any
    log_path: Path
    started_at: float
    status: str = RUNNING
    exit_code: int | None = None
    ended_at: float | None = None
    _handle: Any = field(default=None, repr=False)

    def duration_ms(self) -> int:
        end = self.ended_at or time.time()
        return int((end - self.started_at) * 1000)

    def view(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "command": self.command,
            "runId": self.run_id,
            "status": self.status,
            "exitCode": self.exit_code,
            "startedAt": datetime.fromtimestamp(self.started_at, timezone.utc).isoformat(),
            "durationMs": self.duration_ms(),
            "logPath": str(self.log_path),
            # 被沙箱终止时说明原因（内存/CPU），否则为空
            "sandboxReason": sandbox.kill_reason(self.process),
            # 只带最后一段：前端要的是"现在跑到哪一行"，不是整份日志
            "tail": _tail(self, 400),
        }


def _tail(task: BgTask, max_chars: int) -> str:
    try:
        size = task.log_path.stat().st_size
        if size <= 0:
            return ""
        with open(task.log_path, "rb") as handle:
            handle.seek(max(0, size - 4096))
            raw = handle.read()
    except OSError:
        return ""
    text = decode_bytes(raw).strip()
    return text[-max_chars:] if text else ""


_tasks: dict[str, BgTask] = {}
_lock = threading.RLock()
_counter = 0


def _next_id() -> str:
    global _counter
    with _lock:
        _counter += 1
        return f"bg{int(time.time() * 1000):x}{_counter:02x}"


def _prune() -> None:
    with _lock:
        finished = [task for task in _tasks.values() if task.status != RUNNING]
        if len(finished) <= _MAX_FINISHED:
            return
        finished.sort(key=lambda task: task.started_at)
        for task in finished[: len(finished) - _MAX_FINISHED]:
            _tasks.pop(task.id, None)


def running_count() -> int:
    with _lock:
        return sum(1 for task in _tasks.values() if task.status == RUNNING)


def start(command: str, run_id: str = "") -> BgTask:
    """启动一条命令并立即返回（输出写 ``data_dir/bg/{id}.log``）。

    沙箱开启时由 :mod:`aida_agent.sandbox` 负责创建进程：先挂起、进作业、再恢复，
    内存/CPU 由看门狗盯着。沙箱不可用时按 ``sandbox_fail_closed`` 决定拒绝还是裸跑。
    """
    task_id = _next_id()
    log_path = _log_dir() / f"{task_id}.log"

    if sandbox.enabled():
        try:
            process = sandbox.spawn(command, cwd=home_dir(), log_path=log_path, target="bash")
        except sandbox.SandboxUnavailable as exc:
            if sandbox.fail_closed():
                raise
            logger.warning("沙箱不可用，按 fail-closed=false 降级裸跑：%s", exc)
            process = _plain_spawn(command, log_path)
    else:
        process = _plain_spawn(command, log_path)

    task = BgTask(id=task_id, command=command, run_id=run_id, process=process,
                  log_path=log_path, started_at=time.time())
    with _lock:
        _tasks[task_id] = task
    _prune()
    return task


def _plain_spawn(command: str, log_path: Path) -> subprocess.Popen:
    handle = open(log_path, "ab", buffering=0)
    kwargs: dict[str, Any] = {}
    if os.name == "nt":
        # 独立进程组：taskkill /T 才能连子进程一起收掉
        kwargs["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP
    else:
        kwargs["start_new_session"] = True
    try:
        process = subprocess.Popen(
            command, shell=True, cwd=str(home_dir()),
            stdout=handle, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL, **kwargs,
        )
    except OSError:
        handle.close()
        raise
    process._aida_log_handle = handle  # type: ignore[attr-defined]
    return process


def wait(task: BgTask, seconds: float) -> bool:
    """等最多 ``seconds`` 秒；返回 True 表示已结束。"""
    if task.status != RUNNING:
        return True
    try:
        task.process.wait(timeout=max(0.0, seconds))
    except subprocess.TimeoutExpired:
        return False
    _settle(task)
    return True


def _settle(task: BgTask) -> None:
    code = task.process.poll()
    if code is None:
        return
    blocked = sandbox.kill_reason(task.process) or (
        sandbox.memory_ceiling_hit(task.process) and code != 0)
    if blocked and code != 0:
        # 被看门狗终止：状态是 KILLED 而不是 FAILED——"命令写崩了"和
        # "系统把它按住了"对用户是两回事，排障时第一眼就要能分开
        task.status = KILLED
    else:
        task.status = COMPLETED if code == 0 else FAILED
    task.exit_code = code
    task.ended_at = time.time()
    handle = getattr(task.process, "_aida_log_handle", None)
    if handle is not None:
        try:
            handle.close()
        except OSError:
            pass
        task.process._aida_log_handle = None  # type: ignore[attr-defined]
    if task._handle is not None:
        try:
            task._handle.close()
        except OSError:
            pass
        task._handle = None


def status_of(task_id: str) -> BgTask | None:
    with _lock:
        task = _tasks.get(task_id)
    if task is not None:
        _settle(task)
    return task


def get(task_id: str) -> BgTask | None:
    with _lock:
        return _tasks.get(task_id)


def list_tasks(run_id: str | None = None) -> list[dict[str, Any]]:
    with _lock:
        tasks = list(_tasks.values())
    for task in tasks:
        _settle(task)
    if run_id:
        tasks = [task for task in tasks if task.run_id == run_id]
    tasks.sort(key=lambda task: task.started_at, reverse=True)
    return [task.view() for task in tasks]


def output(task_id: str, max_chars: int = 0, offset: int = 0) -> tuple[str, int, bool] | None:
    """读日志。返回 (文本, 总字符数, 是否截断)；找不到任务返回 None。"""
    task = get(task_id)
    if task is None:
        return None
    _settle(task)
    path = task.log_path
    try:
        size = path.stat().st_size
    except OSError:
        return "", 0, False
    limit_bytes = _MAX_READ_BYTES
    skip = max(0, size - limit_bytes)
    with open(path, "rb") as handle:
        if skip:
            handle.seek(skip)
        raw = handle.read()
    text = decode_bytes(raw)
    if skip:
        # 从中间截断时，第一行大概率是半截命令输出，丢掉它
        cut = text.find("\n")
        text = text[cut + 1:] if cut >= 0 else text
    total = len(text)
    start = max(0, offset)
    if not max_chars or max_chars <= 0:
        max_chars = config.settings.bg_output_chars
    chunk = text[start:start + max_chars]
    truncated = start + len(chunk) < total
    return chunk, total, truncated


def kill(task_id: str) -> bool:
    task = get(task_id)
    if task is None:
        return False
    if task.status != RUNNING:
        return True
    _kill_tree(task.process)
    task.status = KILLED
    task.ended_at = time.time()
    if task._handle is not None:
        try:
            task._handle.close()
        except OSError:
            pass
        task._handle = None
    return True


def _kill_tree(process: Any) -> None:
    # 进程树统一交给 sandbox.terminate：沙箱进程用 TerminateJobObject（连子进程一起），
    # 裸跑进程沿用 taskkill /T（Windows）或 killpg（POSIX）
    sandbox.terminate(process)


def shutdown_all() -> None:
    with _lock:
        tasks = list(_tasks.values())
    for task in tasks:
        if task.status == RUNNING:
            _kill_tree(task.process)


atexit.register(shutdown_all)
