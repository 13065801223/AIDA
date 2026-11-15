"""Redis checkpointer 单测：存取、版本链、线程隔离、写入覆盖。

不用 fakeredis：这里只依赖 10 个命令，自己实现一个内存客户端更可控，
也能顺便测到"put_writes 重试必须覆盖同一槽位"这种真实语义。
"""

from __future__ import annotations

import asyncio

from aida_agent.store.redis_saver import RedisCheckpointSaver, _score

from .fake_redis import FakeRedis


def _saver(ttl: int = 0) -> RedisCheckpointSaver:
    return RedisCheckpointSaver(FakeRedis(), prefix="test", ttl_sec=ttl)


def test_score_accepts_iso_and_number():
    assert _score(1700000000.0) == 1700000000.0
    assert _score("2026-11-15T06:00:00+00:00") > 0
    assert _score(None) > 0


def _checkpoint(cid: str, step: int, value: str = "hi") -> dict:
    return {
        "v": 1,
        "id": cid,
        "ts": f"2026-11-15T06:00:0{step}+00:00",
        "channel_values": {"messages": value},
        "channel_versions": {"messages": step},
        "versions_seen": {},
        "updated_channels": ["messages"],
    }


def test_put_get_roundtrip():
    async def scenario() -> None:
        saver = _saver(ttl=60)
        config = {"configurable": {"thread_id": "t1", "checkpoint_ns": ""}}
        saved = await saver.aput(config, _checkpoint("c1", 1), {"step": 1}, {"messages": 1})
        assert saved["configurable"]["checkpoint_id"] == "c1"

        loaded = await saver.aget_tuple({"configurable": {"thread_id": "t1", "checkpoint_ns": ""}})
        assert loaded is not None
        assert loaded.checkpoint["id"] == "c1"
        assert loaded.checkpoint["channel_values"]["messages"] == "hi"

    asyncio.run(scenario())


def test_version_chain_and_list_order():
    async def scenario() -> None:
        saver = _saver()
        base = {"configurable": {"thread_id": "t2", "checkpoint_ns": ""}}
        first = await saver.aput(base, _checkpoint("c1", 1), {"step": 1}, {"messages": 1})
        second = await saver.aput(
            {"configurable": {**base["configurable"], "checkpoint_id": first["configurable"]["checkpoint_id"]}},
            _checkpoint("c2", 2), {"step": 2}, {"messages": 2},
        )
        assert second["configurable"]["checkpoint_id"] == "c2"

        latest = await saver.aget_tuple(base)
        assert latest.checkpoint["id"] == "c2"
        assert latest.parent_config["configurable"]["checkpoint_id"] == "c1"

        listed = [t.checkpoint["id"] async for t in saver.alist(base)]
        assert listed == ["c2", "c1"]

    asyncio.run(scenario())


def test_threads_are_isolated():
    async def scenario() -> None:
        saver = _saver()
        await saver.aput({"configurable": {"thread_id": "a", "checkpoint_ns": ""}},
                         _checkpoint("c1", 1, "from-a"), {"step": 1}, {})
        other = await saver.aget_tuple({"configurable": {"thread_id": "b", "checkpoint_ns": ""}})
        assert other is None

    asyncio.run(scenario())


def test_put_writes_overwrites_same_slot():
    async def scenario() -> None:
        saver = _saver()
        config = {"configurable": {"thread_id": "t3", "checkpoint_ns": "", "checkpoint_id": "c1"}}
        await saver.aput({"configurable": {"thread_id": "t3", "checkpoint_ns": ""}},
                         _checkpoint("c1", 1), {"step": 1}, {})
        # 同一个 task 重试写同一通道：必须覆盖而不是追加（resume 会重放）
        await saver.aput_writes(config, [("messages", "v1")], task_id="task-1")
        await saver.aput_writes(config, [("messages", "v2")], task_id="task-1")

        loaded = await saver.aget_tuple(config)
        assert loaded.pending_writes == [("task-1", "messages", "v2")]

    asyncio.run(scenario())


def test_sync_api_is_explicitly_unsupported():
    saver = _saver()
    try:
        saver.get_tuple({"configurable": {"thread_id": "x"}})
    except NotImplementedError:
        return
    raise AssertionError("同步接口应当显式不支持，而不是假装能用")
