"""图状态（SPEC §7.1）。

与 SPEC 的差异只有一个字段名：``pending_tool`` 只放"当前要执行的那一个"，
同批次剩下的放 ``pending_queue``。原因是**审批中断必须可重放**——LangGraph 在
resume 时会整节点重跑，一个节点只处理一个工具调用，重跑时输入完全相同，
``interrupt()`` 才能稳定返回同一次决策。把整批调用塞进一个节点里循环，
重跑会重复触发前几个调用的副作用。
"""

from __future__ import annotations

from typing import Annotated, Any, Literal, TypedDict

from langchain_core.messages import AnyMessage
from langgraph.graph.message import add_messages


class AidaState(TypedDict, total=False):
    # 对话消息（add_messages 负责按 id 合并/替换）
    messages: Annotated[list[AnyMessage], add_messages]
    run_id: str
    session_id: str
    # M5：技能落盘要按用户分目录（多用户时互不覆盖）
    user_id: str
    entry: Literal["WEB", "SCHEDULE", "WECHAT", "API"]
    # 已消耗的步数（一次 LLM 调用 = 1 步）
    step: int
    # 当前待执行的工具调用（含 Java 判定结果）
    pending_tool: dict[str, Any] | None
    # 同批次剩余的调用
    pending_queue: list[dict[str, Any]]
    # 已完成的工具结果摘要（落 run 用，不进 prompt）
    tool_results: list[dict[str, Any]]
    # 会话内任务清单（todo_write 覆盖式提交）；每一步注入系统提示词
    todos: list[dict[str, Any]]
    # M3：本轮检索到的知识片段（docId/chunkId/docName/seq/score/quote），每一步注入
    retrieval: list[dict[str, Any]]
    # M3：本轮召回的长期记忆（id/kind/content/score）
    memories: list[dict[str, Any]]
    # M5：技能目录（id/name/description）与本轮显式选中的技能全文
    skills: list[dict[str, Any]]
    active_skills: list[dict[str, Any]]
    # 权限策略快照（Java 下发，仅供展示/兜底）
    policy: dict[str, Any]
    # 运行限制：maxSteps / timeoutSec / maxTokens
    limits: dict[str, Any]
    error: str | None
    # 累计 token 用量
    usage: dict[str, int]
    # 压缩次数（便于日志与 UI 观察）
    compacted: int
    # token_guard 的判定结果，仅用于条件边路由
    need_compact: bool
    # 任务卡（M5-P3）：{goal, constraints[]}，每步注入提示词，压缩时原样保留
    task_card: dict[str, Any]
