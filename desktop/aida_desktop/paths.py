"""磁盘布局：安装目录 / 数据目录 / 日志目录，以及 dev 与打包两种形态的差异。

规则（与 Inno Setup 的安装位置一致）：
  安装目录  %LOCALAPPDATA%\\Programs\\AIDA        只读，随安装包替换
  数据目录  %LOCALAPPDATA%\\AIDA                   用户数据（SQLite/附件/日志/密钥）
  日志目录  <data>/logs

开发模式下安装目录 = 仓库根，数据目录 = <repo>/.aida-desktop-dev，
避免把测试数据写进真实用户目录。
"""

from __future__ import annotations

import os
import sys
from pathlib import Path


def is_frozen() -> bool:
    """PyInstaller 打包后为 True。"""
    return bool(getattr(sys, "frozen", False))


def repo_root() -> Path:
    """开发模式下的仓库根（desktop/aida_desktop/paths.py -> 上三级）。"""
    return Path(__file__).resolve().parents[2]


def install_dir() -> Path:
    if is_frozen():
        # onedir 形态：sys.executable 就是 dist/AIDA/AIDA.exe
        return Path(sys.executable).resolve().parent
    return repo_root()


def bundle_dir() -> Path:
    """只读资源目录（图标、splash、默认配置）。

    PyInstaller onedir 把 datas 放在 _internal/ 下，sys._MEIPASS 指向它。
    """
    if is_frozen():
        return Path(getattr(sys, "_MEIPASS", install_dir()))
    return Path(__file__).resolve().parent / "resources"


def default_data_dir() -> Path:
    base = os.environ.get("LOCALAPPDATA") or os.environ.get("APPDATA") or str(Path.home())
    return Path(base) / "AIDA"


def data_dir(dev: bool) -> Path:
    override = os.environ.get("AIDA_DESKTOP_DATA_DIR")
    if override:
        return Path(override).expanduser()
    if dev:
        return repo_root() / ".aida-desktop-dev"
    return default_data_dir()
