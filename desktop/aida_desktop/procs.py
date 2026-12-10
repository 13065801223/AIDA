"""子进程生命周期：启动、日志落盘、健康检查、进程树回收。

对应 docs/RUN.md 的进程编排契约：
  - 子进程只由它的直接使用者拉起（这里是启动器）
  - 有界等待：健康检查超时按"启动失败"处理，不无限等
  - 可杀：Windows 一律 taskkill /F /T，杀进程树而不是父进程
  - 日志：每个进程一个文件，超过 5MB 轮转一份 .1，不产生无限增长
"""

from __future__ import annotations

import json
import os
import subprocess
import time
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path

CREATE_NO_WINDOW = 0x08000000
LOG_LIMIT_BYTES = 5 * 1024 * 1024


def rotate_log(path: Path) -> None:
    try:
        if path.is_file() and path.stat().st_size > LOG_LIMIT_BYTES:
            backup = path.with_suffix(path.suffix + ".1")
            if backup.exists():
                backup.unlink()
            path.rename(backup)
    except OSError:
        pass


@dataclass
class ChildProcess:
    name: str
    command: list[str]
    cwd: Path
    env: dict[str, str]
    log_path: Path
    process: subprocess.Popen | None = field(default=None, repr=False)

    def start(self) -> None:
        self.log_path.parent.mkdir(parents=True, exist_ok=True)
        rotate_log(self.log_path)
        log = open(self.log_path, "ab", buffering=0)  # noqa: SIM115 - 生命周期与进程一致
        self._log_handle = log
        flags = CREATE_NO_WINDOW
        self.process = subprocess.Popen(  # noqa: S603 - 命令来自本机配置
            self.command,
            cwd=str(self.cwd),
            env=self.env,
            stdin=subprocess.DEVNULL,
            stdout=log,
            stderr=subprocess.STDOUT,
            creationflags=flags,
        )

    def alive(self) -> bool:
        return self.process is not None and self.process.poll() is None

    def pid(self) -> int | None:
        return self.process.pid if self.process else None

    def stop(self, timeout: float = 8.0) -> None:
        if self.process is None:
            return
        pid = self.process.pid
        if self.process.poll() is None:
            kill_tree(pid)
        try:
            self.process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            pass
        try:
            self._log_handle.close()  # type: ignore[attr-defined]
        except Exception:  # noqa: BLE001
            pass

    def tail(self, lines: int = 40) -> str:
        try:
            content = self.log_path.read_text(encoding="utf-8", errors="replace").splitlines()
            return "\n".join(content[-lines:])
        except OSError:
            return ""


def kill_tree(pid: int) -> None:
    """杀整棵进程树。

    为什么必须是 /T：Windows 上 java.exe 会派生 javaw 子进程、PyInstaller 的
    agent 会派生 Playwright/MCP 子进程，只杀父进程会留下孤儿占满内存。
    """
    try:
        subprocess.run(["taskkill", "/F", "/T", "/PID", str(pid)],
                       capture_output=True, timeout=10, creationflags=CREATE_NO_WINDOW)
    except Exception:  # noqa: BLE001
        pass


def wait_health(url: str, timeout: float, interval: float = 0.5,
                accept_json_key: str | None = None) -> bool:
    """轮询 HTTP 健康检查；返回是否在超时内就绪。

    accept_json_key 用于区分"端口通了"与"业务真的起来了"（RUN.md §3）：
    agent 的 /health 必须返回 status=UP，而不是任意 200。
    """
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            with urllib.request.urlopen(url, timeout=2) as response:  # noqa: S310 - 本机回环
                if response.status != 200:
                    continue
                body = response.read(4096)
                if accept_json_key:
                    try:
                        payload = json.loads(body.decode("utf-8", errors="replace"))
                    except json.JSONDecodeError:
                        continue
                    if str(payload.get(accept_json_key, "")).upper() != "UP":
                        continue
                return True
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError):
            time.sleep(interval)
    return False


def default_env() -> dict[str, str]:
    """继承当前环境，但剔掉可能劫持子进程的变量。

    SERVER__PORT 是 WorkBuddy shell 注入的（Spring 会把它当 server.port），
    PYTHONPATH/PYTHONHOME 指向开发机的 venv 时会污染打包后的 agent。
    """
    env = dict(os.environ)
    for key in ("SERVER__PORT", "PYTHONPATH", "PYTHONHOME", "AIDA_PROFILE"):
        env.pop(key, None)
    return env
