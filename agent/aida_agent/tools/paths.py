"""路径解析：绝对路径原样，相对路径挂到工作根目录。

不做 workspace 圈禁——AIDA 要操作整机（"把桌面文件移到 D 盘"是合法需求），
读写范围的管控交给权限引擎的分级门禁（Java 判定）。

工作根本身可配置（``AIDA_AGENT_WORKSPACE_ROOT``）：默认是当前用户主目录，
桌面版安装器与单测都靠它把"家目录"指到别处，避免测试污染真实文件。
"""

from __future__ import annotations

import os
from pathlib import Path

from ..config import settings


def home_dir() -> Path:
    """工作根目录（模型眼里的"用户主目录"）。"""
    configured = (settings.workspace_root or "").strip()
    if configured:
        return Path(configured).expanduser()
    return Path.home()


def resolve_path(raw: str, base: Path | None = None) -> Path:
    if raw is None:
        raise ValueError("路径不能为空")
    text = str(raw).strip().strip('"')
    if not text:
        raise ValueError("路径不能为空")
    if "\x00" in text:
        raise ValueError("路径包含非法字符")
    candidate = Path(os.path.expandvars(text)).expanduser()
    if not candidate.is_absolute():
        candidate = (base or home_dir()) / candidate
    return candidate.resolve()
