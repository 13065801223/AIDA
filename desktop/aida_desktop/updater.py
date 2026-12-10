"""自动更新（P6.4）：清单 → 下载 → SHA256 校验 → 暂存 → 下次启动安装。

清单格式（latest.json，放静态服务器/GitHub Release 均可）：

    {
      "version": "1.0.1",
      "url": "https://example.com/AIDA-1.0.1.zip",
      "sha256": "…64 位十六进制…",
      "notes": "修复…",
      "mandatory": false
    }

为什么"下次启动安装"：Windows 不允许覆盖正在运行的 exe。更新器
（aida-update.exe）等主程序退出后再替换目录，替换前先整目录备份，
失败可回滚。这样不需要提权（安装在 %LOCALAPPDATA%\\Programs），也不需要
把更新做成"下载后立刻重启"的惊吓体验。
"""

from __future__ import annotations

import hashlib
import json
import os
import subprocess
import time
import urllib.request
from pathlib import Path

from .settings import Settings

MANIFEST_TIMEOUT_SEC = 8


def parse_version(text: str) -> tuple[int, ...]:
    parts = []
    for chunk in str(text or "").strip().lstrip("vV").split("."):
        digits = "".join(ch for ch in chunk if ch.isdigit())
        parts.append(int(digits) if digits else 0)
    while len(parts) < 3:
        parts.append(0)
    return tuple(parts[:4])


def is_newer(remote: str, current: str) -> bool:
    return parse_version(remote) > parse_version(current)


def fetch_manifest(url: str, timeout: int = MANIFEST_TIMEOUT_SEC) -> dict | None:
    try:
        with urllib.request.urlopen(url, timeout=timeout) as response:  # noqa: S310
            if response.status != 200:
                return None
            return json.loads(response.read().decode("utf-8", errors="replace"))
    except Exception:  # noqa: BLE001
        return None


def sha256_of(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def pending_file(settings: Settings) -> Path:
    return settings.data_dir / "updates" / "pending.json"


def staged_update(settings: Settings) -> dict | None:
    pending = pending_file(settings)
    if not pending.is_file():
        return None
    try:
        data = json.loads(pending.read_text(encoding="utf-8"))
        archive = Path(data.get("zip", ""))
        if archive.is_file() and data.get("sha256") and sha256_of(archive) == data["sha256"]:
            return data
    except Exception:  # noqa: BLE001
        pass
    return None


def download_and_stage(manifest: dict, settings: Settings) -> Path | None:
    url = str(manifest.get("url") or "")
    expected = str(manifest.get("sha256") or "").lower()
    version = str(manifest.get("version") or "")
    if not url or not expected or not version:
        return None
    target_dir = settings.data_dir / "updates"
    target_dir.mkdir(parents=True, exist_ok=True)
    archive = target_dir / f"AIDA-{version}.zip"
    try:
        with urllib.request.urlopen(url, timeout=60) as response, open(archive, "wb") as out:  # noqa: S310
            while True:
                chunk = response.read(1024 * 256)
                if not chunk:
                    break
                out.write(chunk)
        actual = sha256_of(archive)
        if actual != expected:
            archive.unlink(missing_ok=True)
            raise ValueError(f"SHA256 不符：期望 {expected}，实际 {actual}")
        pending_file(settings).write_text(json.dumps({
            "version": version,
            "zip": str(archive),
            "sha256": expected,
            "notes": manifest.get("notes", ""),
            "stagedAt": int(time.time()),
        }, ensure_ascii=False, indent=2), encoding="utf-8")
        return archive
    except Exception:  # noqa: BLE001
        try:
            archive.unlink(missing_ok=True)
        except OSError:
            pass
        return None


def launch_helper(settings: Settings) -> bool:
    """启动更新助手并让调用方尽快退出（助手会等主进程退出后再替换文件）。"""
    helper = settings.install_dir / "aida-update.exe"
    pending = staged_update(settings)
    if not helper.is_file() or not pending:
        return False
    command = [
        str(helper),
        "--zip", str(pending["zip"]),
        "--install", str(settings.install_dir),
        "--data", str(settings.data_dir),
        "--exe", str(settings.install_dir / "AIDA.exe"),
        "--wait-pid", str(os.getpid()),
    ]
    try:
        subprocess.Popen(command, close_fds=True)  # noqa: S603 - 本机安装目录内的助手
        return True
    except Exception:  # noqa: BLE001
        return False
