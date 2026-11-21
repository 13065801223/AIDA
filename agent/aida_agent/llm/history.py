"""消息装配：把 backend 下发的 history + 本轮输入拼成 LangChain 消息列表。

history 元素形状（SPEC §5.3）：``{"role": "user"|"assistant"|"tool"|"system", "content": "..."}``
M1 只回放纯文本历史：工具调用明细不进历史（省上下文），需要追溯时查 tool_call 表。
"""

from __future__ import annotations

import platform
from pathlib import Path

from langchain_core.messages import AIMessage, BaseMessage, HumanMessage, SystemMessage

from .prompt import build_system_prompt

_MAX_HISTORY_MESSAGES = 200


def environment_facts() -> dict[str, str]:
    return {
        "操作系统": f"{platform.system()} {platform.release()}",
        "主机名": platform.node(),
        "用户": str(Path.home().name),
        "主目录": str(Path.home()),
        "当前时间": _now_text(),
    }


def _now_text() -> str:
    from datetime import datetime

    return datetime.now().strftime("%Y-%m-%d %H:%M")


def build_messages(history: list[dict] | None, user_text: str,
                   user_parts: list[dict] | None = None) -> list[BaseMessage]:
    """``user_parts`` 是 M3.5 的附件装配结果（text + image_url parts）。

    有附件时用它替代纯文本：图片只能以 content parts 形式内联，
    而 "文本 + 图片" 的顺序也必须保持稳定，否则不同端点的解析不一样。
    """
    messages: list[BaseMessage] = [SystemMessage(content=build_system_prompt(environment_facts()))]

    entries = list(history or [])[-_MAX_HISTORY_MESSAGES:]
    for entry in entries:
        role = str(entry.get("role") or "user").lower()
        content = entry.get("content")
        if not isinstance(content, str) or not content.strip():
            continue
        if role == "assistant":
            messages.append(AIMessage(content=content))
        elif role == "system":
            continue  # 历史里的 system 一律丢弃，系统提示只由本模块给出
        else:
            messages.append(HumanMessage(content=content))

    if user_parts:
        messages.append(HumanMessage(content=user_parts))
    else:
        messages.append(HumanMessage(content=user_text))
    return messages
