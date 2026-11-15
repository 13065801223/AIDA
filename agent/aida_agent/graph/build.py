"""图的装配（SPEC §7.2）。

边的关系：

    prepare ──> agent ──> route ──┬─(有 tool_calls)─> tools ─┬─(还有调用)─> tools
                                  │                          └─(本批完成)─> agent
                                  └─(无)──────────> token_guard ─┬─(超阈值)─> compact
                                                                └─(正常)──> finalize

硬约束：``recursion_limit = maxSteps * 3``（在 runtime 里随 config 传），
超限由 LangGraph 抛 GraphRecursionError，runtime 映射成 ``RUN_STEP_LIMIT``。
"""

from __future__ import annotations

from langgraph.graph import END, StateGraph
from langgraph.graph.state import CompiledStateGraph

from .nodes import (
    agent,
    compact,
    finalize,
    prepare,
    route,
    route_after_guard,
    token_guard,
    tools,
)
from .state import AidaState


def _after_route(state: dict) -> str:
    return "tools" if state.get("pending_tool") else "token_guard"


def _after_tools(state: dict) -> str:
    return "tools" if state.get("pending_tool") else "agent"


def build_graph(checkpointer=None) -> CompiledStateGraph:
    graph = StateGraph(AidaState)

    graph.add_node("prepare", prepare)
    graph.add_node("agent", agent)
    graph.add_node("route", route)
    graph.add_node("tools", tools)
    graph.add_node("token_guard", token_guard)
    graph.add_node("compact", compact)
    graph.add_node("finalize", finalize)

    graph.set_entry_point("prepare")
    graph.add_edge("prepare", "agent")
    graph.add_edge("agent", "route")
    graph.add_conditional_edges("route", _after_route, {"tools": "tools", "token_guard": "token_guard"})
    graph.add_conditional_edges("tools", _after_tools, {"tools": "tools", "agent": "agent"})
    graph.add_conditional_edges(
        "token_guard", route_after_guard, {"compact": "compact", "finalize": "finalize"}
    )
    graph.add_edge("compact", "finalize")
    graph.add_edge("finalize", END)

    return graph.compile(checkpointer=checkpointer, name="aida")
