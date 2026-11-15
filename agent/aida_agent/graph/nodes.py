"""图节点实现（SPEC §7.2）。

    prepare → agent → route → tools → token_guard → (compact) → finalize
                        └──────┘  (有 tool_calls 时回到 agent)

三个刻意设计：

1. **审批中断放在 tools 节点的最前面**，节点在 interrupt 之前不做任何副作用。
   LangGraph 在 resume 时会整节点重跑，若 interrupt 之前写了库/发了事件，
   恢复一次就会重复一次（这是 M1 最容易踩的坑）。
2. **tools 节点一次只处理一个调用**，同批次剩下的放 ``pending_queue``，
   由边回到自己继续。这样"重跑"的输入永远等于"首次执行"的输入。
3. **判定只认 Java**：route 里向 backend 要 level；DENY 直接回绝、CONFIRM 走
   interrupt。本地规则只做"收紧"兜底（floor_deny），从不放宽。
"""

from __future__ import annotations

import logging
import time
from typing import Any

from langchain_core.messages import AIMessage, AIMessageChunk, ToolMessage
from langchain_core.runnables import RunnableConfig
from langgraph.types import interrupt

from .. import compaction
from ..config import settings
from ..digest import input_digest
from ..ids import ulid
from ..policy import DENY, estimate_level, floor_deny
from ..tools import execute_tool, has_tool
from ..tools.result import ToolResult
from .state import AidaState

logger = logging.getLogger(__name__)


# --------------------------------------------------------------------- 工具函数

def _conf(config: RunnableConfig) -> dict:
    return config.get("configurable") or {}


def _sink(config: RunnableConfig):
    return _conf(config)["sink"]


def _chunk_text(chunk: Any) -> str:
    content = getattr(chunk, "content", None)
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        parts = []
        for item in content:
            if isinstance(item, str):
                parts.append(item)
            elif isinstance(item, dict) and item.get("type") == "text":
                parts.append(str(item.get("text") or ""))
        return "".join(parts)
    return ""


def _merge_usage(total: dict[str, int], chunk: Any) -> dict[str, int]:
    usage = getattr(chunk, "usage_metadata", None) or {}
    merged = dict(total or {})
    for key in ("input_tokens", "output_tokens", "total_tokens"):
        value = usage.get(key)
        if isinstance(value, int) and value > 0:
            merged[key] = value
    return merged


# --------------------------------------------------------------------- prepare

async def prepare(state: AidaState, config: RunnableConfig) -> dict:
    """载记忆 / 拼系统提示在进入图之前完成（见 llm.history），这里只做初始化。"""
    return {
        "step": state.get("step") or 0,
        "pending_tool": None,
        "pending_queue": [],
        "tool_results": state.get("tool_results") or [],
        "error": None,
        "usage": state.get("usage") or {},
        "compacted": state.get("compacted") or 0,
    }


# --------------------------------------------------------------------- agent

async def agent(state: AidaState, config: RunnableConfig) -> dict:
    conf = _conf(config)
    llm = conf["llm"]
    sink = _sink(config)
    run_id = state.get("run_id", "")

    # 便宜的三层压缩在每次调模型前跑，不产生额外模型调用
    messages = compaction.shrink_before_call(list(state["messages"]))

    message_id = ulid()
    started = False
    merged: AIMessageChunk | None = None
    usage: dict[str, int] = dict(state.get("usage") or {})

    async for chunk in llm.astream(messages):
        merged = chunk if merged is None else merged + chunk
        usage = _merge_usage(usage, chunk)
        text = _chunk_text(chunk)
        if text:
            if not started:
                started = True
                sink.emit("message.start", {"runId": run_id, "messageId": message_id, "role": "assistant"})
            sink.emit("message.delta", {"runId": run_id, "messageId": message_id, "delta": text})

    content = _chunk_text(merged) if merged is not None else ""
    tool_calls = list(getattr(merged, "tool_calls", None) or []) if merged is not None else []
    finish_reason = ""
    if merged is not None:
        meta = getattr(merged, "response_metadata", None) or {}
        finish_reason = str(meta.get("finish_reason") or "")

    if started:
        sink.emit("message.end", {
            "runId": run_id,
            "messageId": message_id,
            "finishReason": finish_reason or ("tool_calls" if tool_calls else "stop"),
            "usage": usage,
        })

    ai_message = AIMessage(
        content=content,
        tool_calls=tool_calls,
        id=message_id,
        usage_metadata=getattr(merged, "usage_metadata", None) if merged is not None else None,
    )
    return {
        "messages": [ai_message],
        "step": int(state.get("step") or 0) + 1,
        "usage": usage,
    }


# --------------------------------------------------------------------- route

def _fallback_decision(call_id: str, name: str, args: dict, digest: str,
                       est_level: str, est_reason: str) -> dict:
    """Java 判定不可用时的兜底（只发生在脱离 backend 单独调试/单测时）。

    用本地只读副本的结论，但把来源写进 reason，日志里也会告警——
    正常链路（backend 存在）永远走 Java 判定，走不到这里。
    """
    logger.warning("权限判定服务缺失，使用本地只读副本判定：tool=%s level=%s", name, est_level)
    return {
        "toolCallId": call_id, "name": name, "args": args, "level": est_level,
        "reason": f"{est_reason}（本地兜底判定，未经过 Java 权限引擎）",
        "approvalId": None, "digest": digest, "expiresAt": None,
    }


async def route(state: AidaState, config: RunnableConfig) -> dict:
    conf = _conf(config)
    sink = _sink(config)
    messages = state["messages"]
    last = messages[-1] if messages else None
    calls = list(getattr(last, "tool_calls", None) or []) if isinstance(last, AIMessage) else []
    if not calls:
        return {"pending_tool": None, "pending_queue": []}

    client = conf.get("decisions")
    run_id = state.get("run_id", "")
    session_id = state.get("session_id", "")
    entry = state.get("entry", "WEB")
    prepared: list[dict[str, Any]] = []

    for call in calls:
        call_id = str(call.get("id") or ulid())
        name = str(call.get("name") or "")
        args = call.get("args") or {}
        if not isinstance(args, dict):
            args = {"_raw": args}
        digest = input_digest(args)

        if not has_tool(name):
            level, reason, approval_id, expires_at = DENY, f"未知工具 {name}", None, None
        else:
            est_level, est_reason = estimate_level(name, args)
            blocked = floor_deny(name, args)
            if blocked:
                level, reason, approval_id, expires_at = DENY, blocked, None, None
            elif client is None:
                fb = _fallback_decision(call_id, name, args, digest, est_level, est_reason)
                level, reason = fb["level"], fb["reason"]
                approval_id, expires_at = None, None
            else:
                decision = await client.decide(
                    run_id=run_id, session_id=session_id, tool_call_id=call_id,
                    tool_name=name, tool_input=args, digest=digest,
                    estimated_level=est_level, estimated_reason=est_reason, entry=entry,
                )
                level, reason = decision.level, decision.reason
                approval_id, expires_at = decision.approval_id, decision.expires_at
                # 本地硬拒绝优先于 Java 的任何结论（只能收紧）
                if blocked:
                    level, reason = DENY, blocked

        sink.emit("tool.start", {
            "runId": run_id, "toolCallId": call_id, "name": name,
            "input": args, "level": level, "reason": reason,
        })
        prepared.append({
            "toolCallId": call_id, "name": name, "args": args, "level": level,
            "reason": reason, "approvalId": approval_id, "digest": digest,
            "expiresAt": expires_at,
        })

    head, rest = prepared[0], prepared[1:]
    return {"pending_tool": head, "pending_queue": rest}


# --------------------------------------------------------------------- tools

def _deny_text(reason: str, tool_name: str) -> str:
    return (f"权限拒绝：{reason or '该操作被拒绝'}。工具 {tool_name} 未执行，"
            "系统会把这个结果如实返回给用户；不要用其他方式重试同一操作。")


async def tools(state: AidaState, config: RunnableConfig) -> dict:
    conf = _conf(config)
    sink = _sink(config)
    call = state.get("pending_tool")
    queue = list(state.get("pending_queue") or [])
    if not call:
        return {}

    call_id = str(call["toolCallId"])
    name = str(call["name"])
    args = call.get("args") or {}
    level = str(call.get("level") or "CONFIRM")
    reason = str(call.get("reason") or "")
    run_id = state.get("run_id", "")

    result: ToolResult | None = None
    status = "OK"
    duration_ms = 0
    emitted_output = False

    if level == DENY:
        status = "DENIED"
        result = ToolResult.failure("PERMISSION_DENIED", _deny_text(reason, name))
    else:
        if level == "CONFIRM":
            answer = interrupt({
                "runId": run_id,
                "approvalId": call.get("approvalId"),
                "toolCallId": call_id,
                "toolName": name,
                "inputDigest": call["digest"],
                "reason": reason,
                "expiresAt": call.get("expiresAt"),
                "input": args,
            })
            answer = answer or {}
            decision = str(answer.get("decision") or "").strip().upper()
            resumed_digest = str(answer.get("inputDigest") or "")
            comment = str(answer.get("comment") or "")
            # 表里存的是 APPROVED/DENIED/EXPIRED，图里认的是 APPROVE/DENY。
            # 这里必须容忍两种写法：曾经后端把 "APPROVED" 直接传下来，
            # 严格等于 "APPROVE" 就永远不成立，用户点了批准也会被判成拒绝。
            approved = decision in {"APPROVE", "APPROVED", "ALLOW", "ALLOWED", "TRUE", "YES", "OK"}
            if resumed_digest != call["digest"]:
                status = "APPROVAL_MISMATCH"
                result = ToolResult.failure(
                    "APPROVAL_MISMATCH",
                    "审批摘要与待执行入参不一致（可能被篡改），已拒绝执行。",
                )
            elif not approved:
                status = "DENIED"
                reason_text = "审批已过期或被拒绝" if decision else "没有拿到审批结论"
                suffix = f"（用户备注：{comment}）" if comment else ""
                result = ToolResult.failure(
                    "PERMISSION_DENIED",
                    f"{reason_text}{suffix}。不要重试同一个操作，请说明原因或换个做法。",
                )

        if result is None:
            # 二次兜底：Java 说 ALLOW 也挡不住灾难性命令
            blocked = floor_deny(name, args)
            started_at = time.monotonic()
            if blocked:
                status = "DENIED"
                result = ToolResult.failure("PERMISSION_DENIED", _deny_text(blocked, name))
            else:
                result = await execute_tool(name, args)
                status = "OK" if result.ok else "FAILED"
            duration_ms = int((time.monotonic() - started_at) * 1000)
            emitted_output = True
            limit = settings.model_preview_chars
            preview = result.preview
            sink.emit("tool.output", {
                "runId": run_id, "toolCallId": call_id,
                "preview": preview[:limit], "truncated": result.truncated or len(preview) > limit,
                "bytes": result.bytes, "ok": result.ok, "errorCode": result.error_code,
            })

    # 收尾统一在这里：DENY / 审批拒绝 / 摘要不符这三种"没执行"的调用也要有
    # tool.output，否则前端卡片会一直停在 loading 态。
    if result is not None and not emitted_output:
        limit = settings.model_preview_chars
        sink.emit("tool.output", {
            "runId": run_id, "toolCallId": call_id,
            "preview": result.preview[:limit], "truncated": len(result.preview) > limit,
            "bytes": result.bytes, "ok": False, "errorCode": result.error_code,
        })
    sink.emit("tool.end", {
        "runId": run_id, "toolCallId": call_id, "status": status,
        "durationMs": duration_ms, "reason": reason if status == "DENIED" else "",
    })

    tool_message = ToolMessage(
        content=result.for_model(settings.model_preview_chars) if result else "(未执行)",
        tool_call_id=call_id,
        name=name,
    )
    record = {
        "toolCallId": call_id, "name": name, "level": level, "status": status,
        "ok": bool(result and result.ok), "errorCode": result.error_code if result else None,
        "bytes": result.bytes if result else 0,
    }
    next_head = queue[0] if queue else None
    return {
        "messages": [tool_message],
        "tool_results": [*(state.get("tool_results") or []), record],
        "pending_tool": next_head,
        "pending_queue": queue[1:] if queue else [],
    }


# --------------------------------------------------------------------- token_guard

async def token_guard(state: AidaState, config: RunnableConfig) -> dict:
    messages = state.get("messages") or []
    used = compaction.estimate_tokens(messages)
    window = max(settings.context_window_tokens, 1)
    ratio = used / window
    limits = state.get("limits") or {}
    max_steps = int(limits.get("maxSteps") or settings.max_steps)

    if int(state.get("step") or 0) >= max_steps:
        logger.warning("step 超限：run=%s step=%s max=%s", state.get("run_id"), state.get("step"), max_steps)
        return {"error": "RUN_STEP_LIMIT", "need_compact": False}

    return {"need_compact": ratio >= settings.compact_threshold}


def route_after_guard(state: AidaState) -> str:
    if state.get("error"):
        return "finalize"
    return "compact" if state.get("need_compact") else "finalize"


# --------------------------------------------------------------------- compact

async def compact(state: AidaState, config: RunnableConfig) -> dict:
    conf = _conf(config)
    utility_llm = conf.get("utility_llm") or conf.get("llm")
    messages = list(state.get("messages") or [])
    active_request = ""
    for message in reversed(messages):
        if message.type == "human":
            active_request = compaction._text_of(message)
            break

    try:
        new_messages = await compaction.compact_history(utility_llm, messages, active_request)
    except Exception as exc:  # 压缩失败不能把整轮打挂
        logger.error("上下文压缩失败，保留原历史：%s", exc)
        return {"need_compact": False}

    logger.info("上下文已压缩：run=%s 原 %d 条 → 1 条", state.get("run_id"), len(messages))
    return {
        "messages": new_messages,
        "compacted": int(state.get("compacted") or 0) + 1,
        "need_compact": False,
    }


# --------------------------------------------------------------------- finalize

async def finalize(state: AidaState, config: RunnableConfig) -> dict:
    """收尾：记忆写入留给 M3，这里只清挂起态（run.completed 由 Java 发）。"""
    return {"pending_tool": None, "pending_queue": []}
