"""Checkpointer 工厂：dev/server 用 Redis，desktop 预留 SQLite，单测用内存。

选型见 SPEC §7.3。**不选 MySQL saver**：没有官方维护版本，升级 LangGraph 时
表结构迁移无人兜底。
"""

from __future__ import annotations

import logging
from pathlib import Path

from ..config import settings

logger = logging.getLogger(__name__)


def _redis_url() -> str:
    auth = f":{settings.redis_password}@" if settings.redis_password else ""
    return f"redis://{auth}{settings.redis_host}:{settings.redis_port}/{settings.redis_db}"


async def create_checkpointer():
    backend = (settings.checkpoint_backend or "memory").strip().lower()

    if backend == "redis":
        from redis.asyncio import Redis

        from .redis_saver import RedisCheckpointSaver

        if not settings.redis_host:
            raise RuntimeError("checkpoint_backend=redis 但 AIDA_REDIS_HOST 未配置")
        client = Redis.from_url(_redis_url(), decode_responses=False)
        await client.ping()  # 连不上就直接失败，不要等到第一次对话才暴雷
        logger.info("checkpoint 使用 Redis：%s:%s db=%s prefix=%s",
                    settings.redis_host, settings.redis_port, settings.redis_db,
                    settings.checkpoint_prefix)
        return RedisCheckpointSaver(client, prefix=settings.checkpoint_prefix,
                                    ttl_sec=settings.checkpoint_ttl_sec)

    if backend == "sqlite":
        import aiosqlite
        from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

        path = Path(settings.checkpoint_sqlite_path or
                    (Path(settings.data_dir) / "checkpoints.sqlite")).expanduser()
        path.parent.mkdir(parents=True, exist_ok=True)
        # 不用 AsyncSqliteSaver.from_conn_string()：它返回的是 async context manager，
        # 只 __aenter__ 不留引用的话，GC 会触发 __aexit__ 把连接关掉，下一次 run
        # 就报 "threads can only be started once"（M5-P6 桌面实测踩到）。
        conn = await aiosqlite.connect(str(path))
        saver = AsyncSqliteSaver(conn)
        await saver.setup()

        async def _aclose() -> None:
            await conn.close()

        # main.py 的收尾只看 aclose 属性，挂在这里就不用为桌面版改生命周期代码
        saver.aclose = _aclose  # type: ignore[attr-defined]
        logger.info("checkpoint 使用 SQLite：%s", path)
        return saver

    from langgraph.checkpoint.memory import InMemorySaver

    logger.warning("checkpoint 使用内存实现（仅测试/临时调试，进程重启即丢）")
    return InMemorySaver()
