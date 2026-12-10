"""取消信号（M2 §6）：backend 写 Redis，agent 在**每个节点入口**检查。

为什么不只靠 ``POST /runs/{id}/cancel`` 打进来的进程内取消：

- 取消请求可能落在另一个进程/另一次请求上（后端重启、反向代理重试、未来的
  远程入口），进程内 ``task.cancel()`` 只对"当前进程里还活着的 task"有效；
- 用户点了取消之后，图可能正卡在一次 LLM 调用或一条 120s 的 bash 上，
  只有到下一个 step 边界才可能响应——所以"信号落 Redis + 边界检查"是唯一
  在两种拓扑（同进程/跨进程）下都成立的方案。

检查必须廉价：一次 ``GET``，失败按"未取消"处理（网络抖动不应该杀掉正常任务），
但会记一条 warning，避免"取消点了没反应"变成不可观测的问题。
"""

from __future__ import annotations

import logging
from typing import Any

from ..config import settings

logger = logging.getLogger(__name__)

_client: Any = None

# desktop：没有 Redis，用进程内集合保存"已取消"标记（runId 不复用，无需 TTL 清理逻辑之外的处理）
_memory_marks: set[str] = set()


class RunCancelled(Exception):
    """节点边界检测到取消信号。"""


def _redis_url() -> str:
    auth = f":{settings.redis_password}@" if settings.redis_password else ""
    return f"redis://{auth}{settings.redis_host}:{settings.redis_port}/{settings.redis_db}"


def _ensure_client():
    global _client
    if _client is not None:
        return _client
    if not settings.redis_host:
        return None
    from redis.asyncio import Redis

    _client = Redis.from_url(_redis_url(), decode_responses=True)
    return _client


def key_of(run_id: str) -> str:
    return f"{settings.cancel_key_prefix}:{run_id}"


async def is_cancelled(run_id: str) -> bool:
    """读一次取消标记。**不消费**标记：同一 run 的多个节点都可能检查到。"""
    if not settings.cancel_check_enabled or not run_id:
        return False
    if (settings.cancel_backend or "redis").strip().lower() == "memory":
        return run_id in _memory_marks
    client = _ensure_client()
    if client is None:
        return False
    try:
        value = await client.get(key_of(run_id))
    except Exception as exc:  # Redis 抖动不应杀掉正常任务
        logger.warning("读取取消信号失败（按未取消处理）：run=%s err=%s", run_id, exc)
        return False
    return bool(value)


async def check(run_id: str) -> None:
    """节点入口调用：命中则抛 ``RunCancelled``。"""
    if await is_cancelled(run_id):
        logger.info("检测到取消信号：run=%s", run_id)
        raise RunCancelled(run_id)


async def request(run_id: str, ttl_sec: int = 3600) -> bool:
    """写取消标记（backend 也可直接写同一个 key）。

    保留 1 小时：run 结束后残留一个 key 无副作用（同一 runId 不会复用），
    比"检查前消费掉"更安全——消费会让后到的节点看不到标记。
    """
    if not run_id:
        return False
    if (settings.cancel_backend or "redis").strip().lower() == "memory":
        _memory_marks.add(run_id)
        # 进程内标记不会无限增长：一个 run 一个字符串，单进程生命周期内可忽略；
        # 真正的上限由"run 数量"决定，而桌面版一次只会有少量并发 run
        if len(_memory_marks) > 1000:
            _memory_marks.clear()
        return True
    client = _ensure_client()
    if client is None:
        return False
    try:
        await client.set(key_of(run_id), "1", ex=max(60, ttl_sec))
        return True
    except Exception as exc:
        logger.warning("写入取消信号失败：run=%s err=%s", run_id, exc)
        return False


async def close() -> None:
    global _client
    _memory_marks.clear()
    if _client is not None:
        try:
            await _client.aclose()
        except Exception:
            pass
        _client = None
