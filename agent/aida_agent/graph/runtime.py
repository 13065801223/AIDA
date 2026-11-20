"""一次 run 的执行器：装配模型、跑图、把结局告诉 backend。

结局用内部事件 ``run.outcome`` 上报（**不转发给前端**）：
- ``COMPLETED``：图正常跑完，带 steps / usage；
- ``WAITING_APPROVAL``：撞到 ``interrupt()``，图已挂起、checkpoint 已存；
- ``FAILED`` / ``CANCELLED`` / ``RUN_STEP_LIMIT``：带 code 与 message。

为什么不让 agent 直接发 ``run.completed``：M0 已定"run 生命周期只有 Java 一个
真相源"（后端才知道超时、落库、取消），agent 只报结局，由 Java 决定对外事件。
"""

from __future__ import annotations

import asyncio
import logging
from dataclasses import dataclass, field
from typing import Any

from langgraph.errors import GraphRecursionError

from ..config import settings
from ..llm import build_chat_model, build_messages
from ..llm.client import ModelSpec
from ..tools import tool_schemas
from .cancel import RunCancelled
from .events import EventSink

logger = logging.getLogger(__name__)

EVENT_OUTCOME = "run.outcome"


class RunError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


@dataclass
class RunHandle:
    run_id: str
    session_id: str
    sink: EventSink
    task: asyncio.Task | None = None
    cancelled: bool = field(default=False)


class RunRegistry:
    """进程内 run 索引：只为取消与并发占用服务，状态真身在 checkpoint 里。"""

    def __init__(self) -> None:
        self._handles: dict[str, RunHandle] = {}
        self._lock = asyncio.Lock()

    async def register(self, handle: RunHandle) -> None:
        async with self._lock:
            self._handles[handle.run_id] = handle

    async def unregister(self, run_id: str) -> None:
        async with self._lock:
            self._handles.pop(run_id, None)

    async def cancel(self, run_id: str) -> bool:
        async with self._lock:
            handle = self._handles.get(run_id)
        if handle is None or handle.task is None:
            return False
        handle.cancelled = True
        handle.task.cancel()
        return True

    def active(self, run_id: str) -> bool:
        return run_id in self._handles


class RunExecutor:
    def __init__(self, graph, registry: RunRegistry):
        self._graph = graph
        self._registry = registry

    # ------------------------------------------------------------------ 入口

    async def run(self, payload: dict[str, Any], sink: EventSink, callback_base: str | None) -> None:
        run_id = str(payload.get("runId") or "")
        session_id = str(payload.get("sessionId") or payload.get("threadId") or "")
        entry = str(payload.get("entry") or "WEB")
        limits = dict(payload.get("limits") or {})
        max_steps = int(limits.get("maxSteps") or settings.max_steps)
        timeout_sec = int(limits.get("timeoutSec") or settings.run_timeout_sec)

        handle = RunHandle(run_id=run_id, session_id=session_id, sink=sink)
        await self._registry.register(handle)
        try:
            spec = ModelSpec.from_payload(payload.get("model"))
            conf = self._build_config(payload, session_id, spec, sink, callback_base, max_steps)

            input_state = {
                "messages": await self._seed_messages(conf, payload),
                "run_id": run_id,
                "session_id": session_id,
                "entry": entry,
                "step": 0,
                "pending_tool": None,
                "pending_queue": [],
                "tool_results": [],
                "policy": payload.get("policy") or {},
                "limits": limits,
                "todos": payload.get("todos") or [],
                "error": None,
                "usage": {},
                "compacted": 0,
            }
            handle.task = asyncio.current_task()
            await self._drive(conf, input_state, sink, run_id, timeout_sec)
        except RunError as exc:
            self._emit_outcome(sink, run_id, "FAILED", error_code=exc.code, message=exc.message)
        except RunCancelled:
            self._emit_outcome(sink, run_id, "CANCELLED", message="run 已被取消")
        except asyncio.CancelledError:
            self._emit_outcome(sink, run_id, "CANCELLED", message="run 已被取消")
            raise
        except Exception as exc:  # 任何未预期异常都要有明确结局，不能静默断流
            logger.exception("run 执行失败：run=%s", run_id)
            self._emit_outcome(sink, run_id, "FAILED", error_code="AGENT_RUN_ERROR",
                               message=f"{type(exc).__name__}: {exc}")
        finally:
            await self._registry.unregister(run_id)
            sink.close()

    async def resume(self, payload: dict[str, Any], sink: EventSink, callback_base: str | None) -> None:
        run_id = str(payload.get("runId") or "")
        session_id = str(payload.get("sessionId") or "")
        limits = dict(payload.get("limits") or {})
        max_steps = int(limits.get("maxSteps") or settings.max_steps)
        timeout_sec = int(limits.get("timeoutSec") or settings.run_timeout_sec)

        handle = RunHandle(run_id=run_id, session_id=session_id, sink=sink)
        await self._registry.register(handle)
        try:
            if not session_id:
                raise RunError("AGENT_BAD_REQUEST", "resume 缺少 sessionId")
            spec = ModelSpec.from_payload(payload.get("model"))
            conf = self._build_config(payload, session_id, spec, sink, callback_base, max_steps)

            state = await self._graph.aget_state(conf)
            if not (state and state.values):
                raise RunError("APPROVAL_EXPIRED", "找不到挂起的 run（checkpoint 已过期或被清理）")

            answer = {
                "approvalId": payload.get("approvalId"),
                "toolCallId": payload.get("toolCallId"),
                "decision": str(payload.get("decision") or "DENY").upper(),
                "inputDigest": payload.get("inputDigest") or "",
                "comment": payload.get("comment") or "",
            }
            from langgraph.types import Command

            handle.task = asyncio.current_task()
            await self._drive(conf, Command(resume=answer), sink, run_id, timeout_sec)
        except RunError as exc:
            self._emit_outcome(sink, run_id, "FAILED", error_code=exc.code, message=exc.message)
        except RunCancelled:
            self._emit_outcome(sink, run_id, "CANCELLED", message="run 已被取消")
        except asyncio.CancelledError:
            self._emit_outcome(sink, run_id, "CANCELLED", message="run 已被取消")
            raise
        except Exception as exc:
            logger.exception("resume 失败：run=%s", run_id)
            self._emit_outcome(sink, run_id, "FAILED", error_code="AGENT_RUN_ERROR",
                               message=f"{type(exc).__name__}: {exc}")
        finally:
            await self._registry.unregister(run_id)
            sink.close()

    # ------------------------------------------------------------------ 内部

    def _build_config(self, payload: dict, session_id: str, spec: ModelSpec,
                      sink: EventSink, callback_base: str | None, max_steps: int) -> dict:
        from ..backend import DecisionClient

        llm = build_chat_model(spec)
        bound = llm.bind_tools(tool_schemas())
        base = callback_base or payload.get("callbackBase")
        decisions = DecisionClient.from_request(base)

        return {
            "configurable": {
                # SPEC §7.3：thread_id = sessionId，审批挂起与断点续跑都挂在会话上
                "thread_id": session_id,
                "sink": sink,
                "llm": bound,
                "utility_llm": llm,
                "decisions": decisions,
            },
            # 硬约束：recursion_limit = maxSteps * 3
            "recursion_limit": max(3, max_steps * 3),
        }

    async def _seed_messages(self, conf: dict, payload: dict) -> list:
        """首轮注入完整历史；同一 thread 已有 checkpoint 时只追加本轮输入。

        ``add_messages`` 是追加语义，如果每次都把整段历史塞进去，会话会成倍膨胀。
        """
        text = str((payload.get("input") or {}).get("text") or "")
        new_messages = build_messages(payload.get("history"), text)
        try:
            state = await self._graph.aget_state(conf)
            existing = (state.values or {}).get("messages") if state else None
        except Exception as exc:  # 读 checkpoint 失败按"新会话"处理，宁可重放历史
            logger.warning("读取 checkpoint 失败，按新会话处理：%s", exc)
            existing = None

        if existing:
            # 已有历史：只追加 system 提示之外的最后一条 user 消息
            return [new_messages[-1]]
        return new_messages

    async def _drive(self, conf: dict, input_state: Any, sink: EventSink, run_id: str,
                     timeout_sec: int) -> None:
        interrupted = False

        async def _iterate() -> None:
            nonlocal interrupted
            async for chunk in self._graph.astream(input_state, conf, stream_mode="updates"):
                if isinstance(chunk, dict) and "__interrupt__" in chunk:
                    interrupted = True

        try:
            await asyncio.wait_for(_iterate(), timeout=max(5, timeout_sec))
        except asyncio.TimeoutError:
            self._emit_outcome(sink, run_id, "FAILED", error_code="RUN_TIMEOUT",
                               message=f"run 超过 {timeout_sec}s 未完成")
            return
        except GraphRecursionError:
            self._emit_outcome(sink, run_id, "FAILED", error_code="RUN_STEP_LIMIT",
                               message="步数超过上限（recursion_limit = maxSteps * 3）")
            return

        state = await self._graph.aget_state(conf)
        values = (state.values if state else {}) or {}
        usage = values.get("usage") or {}
        steps = int(values.get("step") or 0)
        error = values.get("error")

        if interrupted:
            self._emit_outcome(sink, run_id, "WAITING_APPROVAL", steps=steps, usage=usage)
            return
        if error:
            limit_messages = {
                "RUN_STEP_LIMIT": "步数超过上限，已停止",
                "RUN_TOKEN_LIMIT": "token 用量超过上限，已停止",
            }
            self._emit_outcome(sink, run_id, "FAILED", error_code=str(error),
                               message=limit_messages.get(str(error), str(error)))
            return
        self._emit_outcome(sink, run_id, "COMPLETED", steps=steps, usage=usage)

    def _emit_outcome(self, sink: EventSink, run_id: str, status: str, *,
                      steps: int = 0, usage: dict | None = None,
                      error_code: str | None = None, message: str | None = None) -> None:
        data: dict[str, Any] = {
            "runId": run_id, "status": status, "steps": steps, "usage": usage or {},
        }
        if error_code:
            data["code"] = error_code
        if message:
            data["message"] = message
        sink.emit(EVENT_OUTCOME, data)
