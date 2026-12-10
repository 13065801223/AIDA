"""桌面形态（M5-P6）的两条关键路径：进程内取消信号 + SQLite checkpointer。

这两处在 dev 上永远不会执行（dev 用 Redis），只有装机后才暴露，
所以单独钉住：取消要"标记后能读到"，checkpointer 要"重复读写不报
threads can only be started once"。
"""

from __future__ import annotations

import asyncio
from pathlib import Path

import pytest

from aida_agent import config
from aida_agent.graph import cancel as cancel_signal
from aida_agent.store import create_checkpointer


@pytest.mark.asyncio
async def test_memory_cancel_signal_roundtrip(tmp_path, monkeypatch):
    monkeypatch.setattr(config.settings, "cancel_backend", "memory")
    monkeypatch.setattr(config.settings, "cancel_check_enabled", True)
    await cancel_signal.close()

    assert await cancel_signal.is_cancelled("run-1") is False
    assert await cancel_signal.request("run-1") is True
    assert await cancel_signal.is_cancelled("run-1") is True
    # 不消费标记：同一 run 的多个节点都能看到
    assert await cancel_signal.is_cancelled("run-1") is True
    assert await cancel_signal.is_cancelled("run-2") is False
    await cancel_signal.close()


@pytest.mark.asyncio
async def test_sqlite_checkpointer_can_be_reused(tmp_path, monkeypatch):
    db = tmp_path / "checkpoints.sqlite"
    monkeypatch.setattr(config.settings, "checkpoint_backend", "sqlite")
    monkeypatch.setattr(config.settings, "checkpoint_sqlite_path", str(db))
    monkeypatch.setattr(config.settings, "data_dir", str(tmp_path))

    saver = await create_checkpointer()
    assert db.exists()
    # 关键回归：from_conn_string 版本会在第二次访问时抛
    # "threads can only be started once"（连接被 GC 关掉）
    await saver.setup()
    await saver.setup()
    close = getattr(saver, "aclose", None)
    assert close is not None
    await close()


@pytest.mark.asyncio
async def test_sqlite_checkpointer_persists_paths(tmp_path, monkeypatch):
    """同一个文件第二次打开仍可用（重启后继续会话的前提）。"""
    db = tmp_path / "cp2.sqlite"
    monkeypatch.setattr(config.settings, "checkpoint_backend", "sqlite")
    monkeypatch.setattr(config.settings, "checkpoint_sqlite_path", str(db))
    monkeypatch.setattr(config.settings, "data_dir", str(tmp_path))

    first = await create_checkpointer()
    await first.aclose()  # type: ignore[attr-defined]
    second = await create_checkpointer()
    await second.setup()
    await second.aclose()  # type: ignore[attr-defined]
    assert Path(db).exists()
