"""命令行入口。

    AIDA.exe                正常启动（窗口 + 托盘）
    AIDA.exe --minimized    开机自启：先不显示窗口
    AIDA.exe --dev          开发模式：用仓库里的 jar / agent venv
    AIDA.exe --no-window    只起服务（E2E/回归测试用），打印 READY 后阻塞
    AIDA.exe --version      版本号

--no-window 是回归测试的入口：同一套 scripts/e2e-*.py 在 desktop profile 下
通过它跑，不需要窗口，也不需要手动点托盘。
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import signal
import sys
import time

from . import __version__, updater
from .settings import Settings


def _cleanup_backup(settings: Settings) -> None:
    """上一次更新的备份目录：新版本已经跑起来了就可以删。"""
    backup = settings.install_dir.with_name(settings.install_dir.name + ".bak")
    if backup.is_dir() and (settings.install_dir / "AIDA.exe").is_file():
        shutil.rmtree(backup, ignore_errors=True)


def _run_headless(settings: Settings) -> int:
    from .launcher import StartupError, Supervisor

    # 打包成 --windowed 的 exe 没有 stdout：print 会抛 AttributeError，
    # 所以先把输出兜住，并把就绪信息落盘（自动化测试读 ready.json，不依赖控制台）
    if sys.stdout is None:
        sys.stdout = open(os.devnull, "w", encoding="utf-8")  # noqa: SIM115
    if sys.stderr is None:
        sys.stderr = open(os.devnull, "w", encoding="utf-8")  # noqa: SIM115

    supervisor = Supervisor(settings)
    try:
        supervisor.start()
    except StartupError as exc:
        (settings.data_dir / "startup-error.txt").write_text(
            f"{exc.component}\n{exc.detail}", encoding="utf-8")
        print(f"STARTUP_FAILED {exc.component}", flush=True)
        print(exc.detail, flush=True)
        return 2

    login = supervisor.login_url() or f"{supervisor.url()}#/chat"
    (settings.data_dir / "ready.json").write_text(json.dumps({
        "url": supervisor.url(),
        "login": login,
        "backendPort": supervisor.backend_port,
        "agentPort": supervisor.agent_port,
    }, ensure_ascii=False), encoding="utf-8")
    print(f"READY {supervisor.url()} login={login}", flush=True)
    print(f"PORTS backend={supervisor.backend_port} agent={supervisor.agent_port}", flush=True)

    stopping = False

    def handle(_signum, _frame):
        nonlocal stopping
        stopping = True

    signal.signal(signal.SIGINT, handle)
    signal.signal(signal.SIGTERM, handle)
    try:
        while not stopping:
            time.sleep(0.5)
    finally:
        supervisor.stop()
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="AIDA")
    parser.add_argument("--dev", action="store_true", help="使用仓库内的 jar 与 agent venv")
    parser.add_argument("--minimized", action="store_true", help="启动后不显示窗口（开机自启）")
    parser.add_argument("--no-window", action="store_true", help="只起服务，供自动化测试使用")
    parser.add_argument("--version", action="store_true")
    args = parser.parse_args(argv)

    if args.version:
        print(__version__)
        return 0

    settings = Settings(dev=args.dev)
    settings.ensure_dirs()
    _cleanup_backup(settings)

    # 有待安装的更新：先让助手接管，自己尽快退出
    if not args.dev and updater.staged_update(settings):
        if updater.launch_helper(settings):
            return 0

    if args.no_window:
        return _run_headless(settings)

    from .shell import DesktopApp

    return DesktopApp(settings).run(minimized=args.minimized)


if __name__ == "__main__":
    sys.exit(main())
