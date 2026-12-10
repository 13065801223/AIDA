"""更新助手（独立 exe）：等主程序退出 → 备份 → 解压覆盖 → 重启。

它必须是一个**独立进程**：Windows 不允许覆盖正在运行的 AIDA.exe，
而"自己替换自己"在同一个进程里做不到。主程序启动它之后立刻退出，
它用 WaitForSingleObject 等主进程句柄，然后做目录级替换。

失败必回滚：先把安装目录整体改名为 AIDA.bak，再解压新版本；
任何一步失败都把 AIDA.bak 改回来，并重启旧版本。
"""

from __future__ import annotations

import argparse
import ctypes
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path

LOG_NAME = "update.log"


def log(data_dir: Path, message: str) -> None:
    try:
        data_dir.mkdir(parents=True, exist_ok=True)
        with open(data_dir / LOG_NAME, "a", encoding="utf-8") as handle:
            handle.write(f"{time.strftime('%Y-%m-%d %H:%M:%S')} {message}\n")
    except OSError:
        pass


def wait_process_exit(pid: int, timeout_sec: int = 120) -> bool:
    if pid <= 0:
        return True
    kernel32 = ctypes.windll.kernel32
    handle = kernel32.OpenProcess(0x100000, False, pid)  # SYNCHRONIZE
    if not handle:
        return True
    try:
        return kernel32.WaitForSingleObject(handle, timeout_sec * 1000) == 0
    finally:
        kernel32.CloseHandle(handle)


def extract(zip_path: Path, target: Path) -> None:
    with zipfile.ZipFile(zip_path) as archive:
        names = archive.namelist()
        # 兼容"压缩包里套了一层目录"的发行方式
        prefix = ""
        roots = {name.split("/")[0] for name in names if name and not name.startswith("__MACOSX")}
        if len(roots) == 1:
            only = roots.pop()
            if any(name.startswith(only + "/") for name in names) and not (target / only).exists():
                prefix = only + "/"
        for member in archive.infolist():
            if member.is_dir():
                continue
            relative = member.filename[len(prefix):] if prefix and member.filename.startswith(prefix) else member.filename
            if not relative:
                continue
            destination = target / relative
            destination.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(member) as source, open(destination, "wb") as out:
                shutil.copyfileobj(source, out)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--zip", required=True)
    parser.add_argument("--install", required=True)
    parser.add_argument("--data", required=True)
    parser.add_argument("--exe", required=True)
    parser.add_argument("--wait-pid", type=int, default=0)
    args = parser.parse_args()

    zip_path = Path(args.zip)
    install = Path(args.install)
    data_dir = Path(args.data)
    exe = Path(args.exe)
    backup = install.with_name(install.name + ".bak")

    log(data_dir, f"更新开始：zip={zip_path} install={install}")
    if not wait_process_exit(args.wait_pid):
        log(data_dir, "等待主进程退出超时，放弃更新")
        return 2

    staging = Path(tempfile.mkdtemp(prefix="aida-update-", dir=str(install.parent)))
    try:
        extract(zip_path, staging)
        if not (staging / "AIDA.exe").is_file():
            raise RuntimeError("更新包不完整：缺少 AIDA.exe")
        if backup.exists():
            shutil.rmtree(backup, ignore_errors=True)
        install.rename(backup)
        try:
            staging.rename(install)
        except Exception:
            backup.rename(install)
            raise
        log(data_dir, f"更新完成：{install}")
    except Exception as exc:  # noqa: BLE001
        log(data_dir, f"更新失败：{exc}")
        if not install.exists() and backup.exists():
            backup.rename(install)
        _restart(exe)
        return 1
    finally:
        shutil.rmtree(staging, ignore_errors=True)
        try:
            zip_path.unlink(missing_ok=True)
            (data_dir / "updates" / "pending.json").unlink(missing_ok=True)
        except OSError:
            pass

    _restart(exe)
    return 0


def _restart(exe: Path) -> None:
    try:
        if exe.is_file():
            subprocess.Popen([str(exe)], close_fds=True)  # noqa: S603
    except Exception:  # noqa: BLE001
        pass


if __name__ == "__main__":
    sys.exit(main())
