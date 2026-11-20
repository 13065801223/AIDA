"""测试公共夹具。

刻意不用 pytest 自带的 ``tmp_path``：本机的命令沙箱会在
``shutil.rmtree`` 上触发批量删除守卫（``%TEMP%`` 下建控制目录失败），
导致 fixture setup 直接 SystemExit。改成在仓库内 ``.tmp/`` 下现建现用、
不删不清理——测试要断言的是"文件是否被写"，不是磁盘整洁。

留在这里的临时目录已被 ``.gitignore`` 忽略。
"""

from __future__ import annotations

import uuid
from pathlib import Path

import pytest

from aida_agent.config import settings

_ROOT = Path(__file__).resolve().parent.parent / ".tmp" / "pytest"


@pytest.fixture()
def workdir() -> Path:
    base = _ROOT / uuid.uuid4().hex[:12]
    base.mkdir(parents=True, exist_ok=True)
    return base


@pytest.fixture()
def fake_home(workdir, monkeypatch) -> Path:
    """把"用户主目录"指到临时目录：测试绝不往真实桌面写东西。"""
    home = workdir / "home"
    home.mkdir(exist_ok=True)
    monkeypatch.setattr(settings, "workspace_root", str(home))
    return home


@pytest.fixture(autouse=True)
def _no_cancel_signal(monkeypatch):
    """单测不连 Redis 读取消标记：每次节点入口一次 GET 会让测试慢且依赖外部服务。

    取消语义本身由 ``test_m2_cancel.py`` 用假 Redis 覆盖。
    """
    monkeypatch.setattr(settings, "cancel_check_enabled", False)
