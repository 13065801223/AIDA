"""审批闭环的图级测试（fake LLM，不打网络）。

覆盖任务卡验收 3 的核心语义：
1. CONFIRM 级调用会挂起（``interrupt``），此时文件**不能**被写；
2. APPROVE 后真的执行；
3. DENY 后不执行，并且模型能读到拒绝原因；
4. 摘要不一致判 APPROVAL_MISMATCH 且不执行；
5. DENY 级（硬拒绝）不弹审批、直接回绝。

为什么用 ``asyncio.run`` 包成同步用例而不是 ``async def``：本机命令沙箱会给
pytest-asyncio 的异步夹具注入删除守卫（``%TEMP%`` 下建控制目录失败），
导致进程被直接终止；同步用例 + 显式事件循环不经过那层夹具，测试语义不变。

checkpointer 用自研的 ``RedisCheckpointSaver`` + 内存假客户端：既测图与审批语义，
也顺带验证状态在 interrupt/resume 之间真的存回来了。
"""

from __future__ import annotations

import asyncio
from pathlib import Path
from typing import Any

from langchain_core.callbacks import CallbackManagerForLLMRun
from langchain_core.language_models import BaseChatModel
from langchain_core.messages import AIMessage, BaseMessage, HumanMessage
from langchain_core.outputs import ChatGeneration, ChatResult
from langgraph.types import Command

from aida_agent.graph import EventSink, build_graph
from aida_agent.graph.state import AidaState
from aida_agent.store.redis_saver import RedisCheckpointSaver

from .fake_redis import FakeRedis


class ScriptedChatModel(BaseChatModel):
    """按脚本逐条吐 AIMessage，用来驱动 agent↔tools 循环。"""

    responses: list[AIMessage]
    calls: int = 0

    @property
    def _llm_type(self) -> str:
        return "scripted"

    def _generate(self, messages: list[BaseMessage], stop: list[str] | None = None,
                  run_manager: CallbackManagerForLLMRun | None = None,
                  **kwargs: Any) -> ChatResult:
        index = min(self.calls, len(self.responses) - 1)
        self.calls += 1
        return ChatResult(generations=[ChatGeneration(message=self.responses[index])])


def _saver() -> RedisCheckpointSaver:
    return RedisCheckpointSaver(FakeRedis(), prefix="test", ttl_sec=0)


def _initial_state(text: str) -> AidaState:
    return AidaState(
        messages=[HumanMessage(content=text)],
        run_id="rn_test",
        session_id="ss_test",
        entry="WEB",
        step=0,
        pending_tool=None,
        pending_queue=[],
        tool_results=[],
        policy={},
        limits={"maxSteps": 8},
        error=None,
        usage={},
        compacted=0,
        need_compact=False,
    )


def _config(sink: EventSink, model: ScriptedChatModel, thread: str = "ss_test") -> dict:
    return {
        "configurable": {
            "thread_id": thread,
            "sink": sink,
            "llm": model,
            "utility_llm": model,
            # 本地兜底判定：ALLOW 抬到 CONFIRM，DENY 保持 DENY（不依赖 Java）
            "decisions": None,
        },
        "recursion_limit": 24,
    }


async def _collect(sink: EventSink) -> list[tuple[str, dict]]:
    """先关通道再读：sink 的消费端靠结束哨兵退出，生产代码里由 RunExecutor 负责。"""
    sink.close()
    events = []
    async for item in sink.stream():
        events.append(item)
    return events


def _names(events: list[tuple[str, dict]], name: str) -> list[dict]:
    return [data for event, data in events if event == name]


def _delete_call(call_id: str, target: Path) -> AIMessage:
    """删除动作触发 CONFIRM（写文件现在默认放行，不再适合做审批用例）。"""
    return AIMessage(
        content="",
        tool_calls=[{
            "name": "bash",
            "args": {"command": f'del "{target}"'},
            "id": call_id,
            "type": "tool_call",
        }],
    )


def test_confirm_interrupts_then_approve_executes(workdir: Path, fake_home: Path):
    async def scenario() -> None:
        target = workdir / "victim.txt"
        target.write_text("important", encoding="utf-8")
        model = ScriptedChatModel(responses=[
            _delete_call("call_1", target),
            AIMessage(content="已删除"),
        ])
        graph = build_graph(_saver())
        sink = EventSink()
        config = _config(sink, model)

        await graph.ainvoke(_initial_state("写个文件"), config)
        events = await _collect(sink)

        starts = _names(events, "tool.start")
        assert starts and starts[0]["level"] == "CONFIRM", events
        assert target.exists(), "审批前不能删除"

        pending = (await graph.aget_state(config)).values["pending_tool"]
        assert pending["level"] == "CONFIRM"

        sink2 = EventSink()
        resumed = {**config, "configurable": {**config["configurable"], "sink": sink2}}
        # 后端历史上传的是表里的状态 "APPROVED"，而不是图里的 "APPROVE"：
        # 严格相等判断曾导致"点了批准照样被判成拒绝"，这里锁住这个回归。
        await graph.ainvoke(Command(resume={
            "approvalId": None, "toolCallId": "call_1",
            "decision": "APPROVED", "inputDigest": pending["digest"],
        }), resumed)
        events2 = await _collect(sink2)

        assert not target.exists(), "批准后必须真的执行"
        outputs = _names(events2, "tool.output")
        assert outputs and outputs[0]["ok"] is True

    asyncio.run(scenario())


def test_confirm_denied_does_not_execute(workdir: Path, fake_home: Path):
    async def scenario() -> None:
        target = workdir / "victim.txt"
        target.write_text("important", encoding="utf-8")
        model = ScriptedChatModel(responses=[
            _delete_call("call_2", target),
            AIMessage(content="好的，不删了"),
        ])
        graph = build_graph(_saver())
        config = _config(EventSink(), model)
        await graph.ainvoke(_initial_state("写个文件"), config)
        pending = (await graph.aget_state(config)).values["pending_tool"]

        sink2 = EventSink()
        resumed = {**config, "configurable": {**config["configurable"], "sink": sink2}}
        await graph.ainvoke(Command(resume={
            "decision": "DENY", "inputDigest": pending["digest"], "comment": "不要动我的文件",
        }), resumed)
        await _collect(sink2)

        assert target.exists(), "拒绝后文件必须还在"
        messages = (await graph.aget_state(resumed)).values["messages"]
        tool_messages = [m for m in messages if m.type == "tool"]
        assert tool_messages and "拒绝" in tool_messages[-1].content

    asyncio.run(scenario())


def test_digest_mismatch_blocks_execution(workdir: Path, fake_home: Path):
    async def scenario() -> None:
        target = workdir / "victim.txt"
        target.write_text("important", encoding="utf-8")
        model = ScriptedChatModel(responses=[
            _delete_call("call_3", target),
            AIMessage(content="ok"),
        ])
        graph = build_graph(_saver())
        config = _config(EventSink(), model)
        await graph.ainvoke(_initial_state("写个文件"), config)

        sink2 = EventSink()
        resumed = {**config, "configurable": {**config["configurable"], "sink": sink2}}
        await graph.ainvoke(Command(resume={
            "decision": "APPROVE", "inputDigest": "sha256:deadbeef",
        }), resumed)
        events = await _collect(sink2)

        assert target.exists(), "摘要不一致不能执行"
        ends = _names(events, "tool.end")
        assert ends and ends[0]["status"] == "APPROVAL_MISMATCH"

    asyncio.run(scenario())


def test_hard_deny_skips_approval(workdir: Path, fake_home: Path):
    async def scenario() -> None:
        model = ScriptedChatModel(responses=[
            AIMessage(content="", tool_calls=[{
                "name": "bash", "args": {"command": "shutdown /s /t 0"},
                "id": "call_4", "type": "tool_call",
            }]),
            AIMessage(content="这个我不能做"),
        ])
        graph = build_graph(_saver())
        sink = EventSink()
        config = _config(sink, model)
        await graph.ainvoke(_initial_state("关机"), config)
        events = await _collect(sink)

        starts = _names(events, "tool.start")
        assert starts and starts[0]["level"] == "DENY"
        ends = _names(events, "tool.end")
        assert ends and ends[0]["status"] == "DENIED"

        messages = (await graph.aget_state(config)).values["messages"]
        tool_text = " ".join(m.content for m in messages if m.type == "tool")
        assert "权限拒绝" in tool_text

    asyncio.run(scenario())


def test_allow_tool_runs_without_approval(workdir: Path, fake_home: Path):
    async def scenario() -> None:
        model = ScriptedChatModel(responses=[
            AIMessage(content="", tool_calls=[{
                "name": "list_dir", "args": {"path": "."},
                "id": "call_5", "type": "tool_call",
            }]),
            AIMessage(content="目录已列出"),
        ])
        graph = build_graph(_saver())
        sink = EventSink()
        await graph.ainvoke(_initial_state("看看目录"), _config(sink, model))
        events = await _collect(sink)

        starts = _names(events, "tool.start")
        assert starts and starts[0]["level"] == "ALLOW"
        outputs = _names(events, "tool.output")
        assert outputs and outputs[0]["ok"] is True

    asyncio.run(scenario())
