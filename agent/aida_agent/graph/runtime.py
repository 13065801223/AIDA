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
from pathlib import Path
from typing import Any

from langgraph.errors import GraphRecursionError

from .. import kb, mcp
from ..backend.skill_client import SkillClient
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
        user_text = str((payload.get("input") or {}).get("text") or "")

        handle = RunHandle(run_id=run_id, session_id=session_id, sink=sink)
        await self._registry.register(handle)
        kb_rt = None
        conf: dict | None = None
        handed_off = False
        try:
            spec = ModelSpec.from_payload(payload.get("model"))
            # M5-P2：MCP 是懒启动的，第一次 run 才拉起外部进程。
            # 给它一个有界等待（默认 25s），超时不是失败——只是这轮少几个外部工具；
            # 放在 _build_config 之前，是因为 bind_tools 只认已经拉到的工具清单。
            await self._prepare_mcp(run_id, payload)
            conf = self._build_config(payload, session_id, spec, sink, callback_base, max_steps)

            # M3：检索与记忆召回在进图之前做——图里每步都会注入同一份背景资料，
            # 放进图节点会让"重跑一步"变成"重新检索一次"，既慢又可能前后不一致。
            kb_rt, retrieval, memories = await self._prepare_knowledge(payload, session_id, run_id, user_text)
            if retrieval or memories:
                # memoryCount 只用于可观测（界面/验收）：引用落库仍然只认 items
                sink.emit("kb.citations", {
                    "runId": run_id,
                    "userId": kb_rt.user_id if kb_rt else "",
                    "memoryCount": len(memories),
                    "items": [{k: v for k, v in item.items() if k != "text"} for item in retrieval],
                })

            # M3.5：附件在进图前装配（图片内联 / 文档转文本）。
            # 放在这里而不是图节点里，理由与检索相同：重跑一步不该重新下载 20MB。
            prepared = await self._prepare_attachments(payload, spec, callback_base, run_id)

            input_state = {
                "messages": await self._seed_messages(
                    conf, payload, prepared.parts if prepared else None),
                "run_id": run_id,
                "session_id": session_id,
                "user_id": str(payload.get("userId") or ""),
                "entry": entry,
                "step": 0,
                "pending_tool": None,
                "pending_queue": [],
                "tool_results": [],
                "policy": payload.get("policy") or {},
                "limits": limits,
                "todos": payload.get("todos") or [],
                "retrieval": retrieval,
                "memories": memories,
                "skills": payload.get("skills") or [],
                "active_skills": payload.get("activeSkills") or [],
                "error": None,
                "usage": {},
                "compacted": 0,
            }
            handle.task = asyncio.current_task()
            status, answer = await self._drive(conf, input_state, sink, run_id, timeout_sec)
            if status == "COMPLETED" and kb_rt is not None:
                # 记忆抽取放到后台任务：它要再调一次模型，不该让用户多等两秒
                asyncio.create_task(self._remember(kb_rt, conf, user_text, answer))
                handed_off = True
        except RunError as exc:
            self._emit_outcome(sink, run_id, "FAILED", error_code=exc.code, message=exc.message)
        except RunCancelled:
            await self._emit_cancelled(conf, sink, run_id)
        except asyncio.CancelledError:
            await self._emit_cancelled(conf, sink, run_id)
            raise
        except Exception as exc:  # 任何未预期异常都要有明确结局，不能静默断流
            logger.exception("run 执行失败：run=%s", run_id)
            self._emit_outcome(sink, run_id, "FAILED", error_code="AGENT_RUN_ERROR",
                               message=f"{type(exc).__name__}: {exc}")
        finally:
            if kb_rt is not None and not handed_off:
                await kb_rt.close()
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
        kb_rt = None
        conf: dict | None = None
        handed_off = False
        try:
            if not session_id:
                raise RunError("AGENT_BAD_REQUEST", "resume 缺少 sessionId")
            spec = ModelSpec.from_payload(payload.get("model"))
            conf = self._build_config(payload, session_id, spec, sink, callback_base, max_steps)
            # 恢复时不重新检索：图里 state 已有本轮背景资料，换一份会让前后两步看到不同的证据
            kb_rt = self._knowledge_only(payload, session_id, run_id)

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
            status, final_text = await self._drive(conf, Command(resume=answer), sink, run_id, timeout_sec)
            if status == "COMPLETED" and kb_rt is not None:
                user_text = ""
                for message in reversed((state.values or {}).get("messages") or []):
                    if getattr(message, "type", "") == "human":
                        user_text = str(getattr(message, "content", "") or "")
                        break
                asyncio.create_task(self._remember(kb_rt, conf, user_text, final_text))
                handed_off = True
        except RunError as exc:
            self._emit_outcome(sink, run_id, "FAILED", error_code=exc.code, message=exc.message)
        except RunCancelled:
            await self._emit_cancelled(conf, sink, run_id)
        except asyncio.CancelledError:
            await self._emit_cancelled(conf, sink, run_id)
            raise
        except Exception as exc:
            logger.exception("resume 失败：run=%s", run_id)
            self._emit_outcome(sink, run_id, "FAILED", error_code="AGENT_RUN_ERROR",
                               message=f"{type(exc).__name__}: {exc}")
        finally:
            if kb_rt is not None and not handed_off:
                await kb_rt.close()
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
                "skill_client": SkillClient.from_request(base, str(payload.get("userId") or "")),
            },
            # 硬约束：recursion_limit = maxSteps * 3
            "recursion_limit": max(3, max_steps * 3),
        }

    # ------------------------------------------------------------------ 知识库（M3）

    # ------------------------------------------------------------------ MCP（M5）

    async def _prepare_mcp(self, run_id: str, payload: dict | None = None) -> None:
        """确保外部 MCP 工具就绪；任何异常都只意味着本轮没有外部工具。

        账号级配置（payload.mcpServers，含解密后的密钥）在这里合并进 manager：
        换了 Key / 加了服务，下一条消息就生效，不用重启 agent。
        """
        try:
            if payload is not None:
                mcp.configure(payload.get("mcpServers"))
            await mcp.ensure_ready()
            ready = mcp.tool_schemas()
            if ready:
                logger.info("MCP 工具已注入：run=%s %d 个", run_id, len(ready))
        except Exception as exc:  # noqa: BLE001 - 外部进程不能影响主链路
            logger.warning("MCP 装配失败（本轮无外部工具）：run=%s err=%s", run_id, exc)

    async def _prepare_knowledge(self, payload: dict, session_id: str, run_id: str,
                                 query: str) -> tuple[Any, list[dict], list[dict]]:
        """检索 + 记忆召回。任何一步失败都只是"这一轮没有背景资料"，不能影响聊天。"""
        kb_rt = kb.runtime_from(payload, session_id=session_id, run_id=run_id)
        if kb_rt is None:
            logger.info("本轮无知识库上下文：未下发 embedding 配置或开关关闭（run=%s）", run_id)
            return None, [], []
        if not query.strip() or not kb_rt.user_id:
            logger.warning("跳过检索：run=%s query空=%s userId空=%s",
                           run_id, not query.strip(), not kb_rt.user_id)
            return kb_rt, [], []
        retrieval: list[dict] = []
        memories: list[dict] = []
        try:
            retrieval = await kb.retrieve(query, kb_rt.user_id, kb_rt.store, kb_rt.embedder,
                                          kb_rt.retrieval, kb_rt.model)
        except Exception as exc:  # noqa: BLE001
            logger.warning("知识库检索失败（继续无资料回答）：%s", exc)
        try:
            memories = await kb.memory.recall(query, kb_rt.user_id, kb_rt.store, kb_rt.embedder,
                                              kb_rt.memory, kb_rt.notifier)
        except Exception as exc:  # noqa: BLE001
            logger.warning("记忆召回失败（继续无记忆回答）：%s", exc)
        if retrieval or memories:
            logger.info("背景资料：run=%s 片段=%d 记忆=%d", run_id, len(retrieval), len(memories))
        return kb_rt, retrieval, memories

    async def _prepare_attachments(self, payload: dict, spec, callback_base: str | None,
                                   run_id: str):
        """下载并装配附件（M3.5）。任何异常都只让"这一轮没有附件内容"，不影响对话。"""
        from .. import attachments as attachment_mod

        meta = attachment_mod.parse_meta((payload.get("input") or {}).get("attachments"))
        if not meta:
            return None
        base = callback_base or payload.get("callbackBase") or settings.backend_base_url
        fetcher = attachment_mod.AttachmentFetcher(
            str(base or ""), settings.backend_token, str(payload.get("userId") or ""))
        text = str((payload.get("input") or {}).get("text") or "")
        try:
            prepared = await attachment_mod.build_user_content(
                meta, fetcher=fetcher, text=text, vision=spec.supports_images,
                temp_dir=self._attachment_dir(run_id))
        except Exception as exc:  # noqa: BLE001 - 附件是加分项
            logger.exception("附件装配失败（本轮按纯文本继续）：run=%s err=%s", run_id, exc)
            return None
        logger.info("附件装配：run=%s 图片=%d 文档=%d 失败=%d vision=%s",
                    run_id, prepared.images_inlined, prepared.documents_parsed,
                    len(prepared.failures),
                    spec.vision_state or ("未确认(按支持处理)" if not spec.vision else "支持"))
        return prepared

    def _attachment_dir(self, run_id: str) -> Path:
        configured = settings.attachment_temp_dir
        base = (Path(configured).expanduser() if configured
                else Path(settings.data_dir).expanduser() / "tmp" / "attachments")
        return base / (run_id or "run")

    def _knowledge_only(self, payload: dict, session_id: str, run_id: str) -> Any:
        try:
            return kb.runtime_from(payload, session_id=session_id, run_id=run_id)
        except Exception as exc:  # noqa: BLE001
            logger.warning("恢复时装配知识库失败：%s", exc)
            return None

    async def _remember(self, kb_rt: Any, conf: dict, user_text: str, answer: str) -> None:
        """回合结束后异步抽取 0~3 条记忆（用 utility 模型，省钱）。"""
        try:
            configurable = conf.get("configurable") or {}
            llm = configurable.get("utility_llm") or configurable.get("llm")
            if llm is None:
                return
            candidates = await kb.memory.extract(llm, user_text, answer,
                                                 kb_rt.memory.max_candidates)
            if not candidates:
                logger.debug("本轮没有值得记住的信息：run=%s", kb_rt.run_id)
                return
            saved = await kb.memory.save(candidates, kb_rt.user_id, kb_rt.session_id, kb_rt.run_id,
                                         kb_rt.store, kb_rt.embedder, kb_rt.memory, kb_rt.notifier)
            logger.info("记忆已沉淀：run=%s 新增 %d 条", kb_rt.run_id, len(saved))
        except Exception as exc:  # noqa: BLE001 - 记忆是加分项
            logger.warning("记忆抽取失败（忽略）：%s", exc)
        finally:
            await kb_rt.close()

    async def _seed_messages(self, conf: dict, payload: dict,
                             user_parts: list[dict] | None = None) -> list:
        """首轮注入完整历史；同一 thread 已有 checkpoint 时只追加本轮输入。

        ``add_messages`` 是追加语义，如果每次都把整段历史塞进去，会话会成倍膨胀。
        """
        text = str((payload.get("input") or {}).get("text") or "")
        new_messages = build_messages(payload.get("history"), text, user_parts)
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
                     timeout_sec: int) -> tuple[str, str]:
        """跑图并返回 (终态, 最后一条 assistant 文本)。

        返回文本是为了"回合结束后抽记忆"：抽取要看用户问了什么、助手答了什么，
        而不是让后台任务再去翻一遍 checkpoint。
        """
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
            return "FAILED", ""
        except GraphRecursionError:
            self._emit_outcome(sink, run_id, "FAILED", error_code="RUN_STEP_LIMIT",
                               message="步数超过上限（recursion_limit = maxSteps * 3）")
            return "FAILED", ""

        state = await self._graph.aget_state(conf)
        values = (state.values if state else {}) or {}
        usage = values.get("usage") or {}
        steps = int(values.get("step") or 0)
        error = values.get("error")
        answer = ""
        for message in reversed(values.get("messages") or []):
            if getattr(message, "type", "") == "ai":
                answer = str(getattr(message, "content", "") or "")
                break

        if interrupted:
            self._emit_outcome(sink, run_id, "WAITING_APPROVAL", steps=steps, usage=usage)
            return "WAITING_APPROVAL", answer
        if error:
            limit_messages = {
                "RUN_STEP_LIMIT": "步数超过上限，已停止",
                "RUN_TOKEN_LIMIT": "token 用量超过上限，已停止",
            }
            self._emit_outcome(sink, run_id, "FAILED", error_code=str(error),
                               message=limit_messages.get(str(error), str(error)))
            return "FAILED", answer
        self._emit_outcome(sink, run_id, "COMPLETED", steps=steps, usage=usage)
        return "COMPLETED", answer

    async def _emit_cancelled(self, conf: dict | None, sink: EventSink, run_id: str) -> None:
        """取消时也要带上已跑的步数与用量：否则界面显示"0 步 / 0 token"，像是没开始就结束了。"""
        steps, usage = 0, {}
        if conf is not None:
            try:
                state = await self._graph.aget_state(conf)
                values = (state.values if state else {}) or {}
                steps = int(values.get("step") or 0)
                usage = dict(values.get("usage") or {})
            except Exception:  # noqa: BLE001 - 读 checkpoint 失败不影响取消本身
                pass
        self._emit_outcome(sink, run_id, "CANCELLED", steps=steps, usage=usage,
                           message="run 已被取消")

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
