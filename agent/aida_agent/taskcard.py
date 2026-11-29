"""任务卡：本轮"总目标 + 已确认约束"，压缩时不可丢。

为什么需要它：四层压缩里最狠的一层（模型总结）会把整段历史换成一份摘要，
而摘要天然会丢细节——"不要动 D 盘那个目录""必须用 UTF-8 保存"这类约束
一旦被压掉，模型后面就会犯已经纠正过的错。

做法：进入图时用**确定性规则**从用户消息里抽一次（不额外调模型），
之后每步作为临时 system 片段注入；压缩时把它原样拼回压缩后的上下文，
界面上单独展示并标"不可压缩"。

为什么不用模型抽：任务是"别丢约束"，而模型总结正是会丢细节的那一环；
用同一个会丢东西的工具去保护要保护的东西，逻辑上说不通。规则版哪怕漏几条，
它抽到的那些**一定**还在。
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Any

# 约束的语法标记。宁可少抓几条，也不要抓一堆"然后""接着"这种废话
_CONSTRAINT_MARKERS = (
    "不要", "别", "不要动", "禁止", "不能", "不准", "不得", "请勿", "切勿",
    "必须", "务必", "一定要", "只能", "仅", "只允许", "记得", "记住", "注意",
    "要求", "约束", "限制", "保留", "保持",
    "must", "must not", "do not", "don't", "never", "only", "always", "keep",
)

# 附件占位符与代码块不该进任务卡
_NOISE = re.compile(r"\[图片[^\]]*\]|\[(?:附件|文件)[^\]]*\]")
_MAX_GOAL = 300
_MAX_CONSTRAINTS = 8
_MAX_CONSTRAINT_LEN = 120


@dataclass
class TaskCard:
    goal: str = ""
    constraints: list[str] = field(default_factory=list)

    def to_dict(self) -> dict[str, Any]:
        return {"goal": self.goal, "constraints": list(self.constraints)}

    def empty(self) -> bool:
        return not self.goal and not self.constraints

    def render(self) -> str:
        """注入提示词/压缩后消息的文本形态。"""
        if self.empty():
            return ""
        lines = ["【任务卡（不可压缩：这是本轮的总目标与已确认约束）】"]
        if self.goal:
            lines.append(f"目标：{self.goal}")
        if self.constraints:
            lines.append("约束：")
            lines.extend(f"- {item}" for item in self.constraints)
        return "\n".join(lines)


def extract(text: str) -> TaskCard:
    """从一条用户消息里抽目标与约束（纯规则，可单测）。"""
    if not text:
        return TaskCard()
    cleaned = _NOISE.sub(" ", text).strip()
    if not cleaned:
        return TaskCard()

    paragraphs = [p.strip() for p in re.split(r"\n\s*\n", cleaned) if p.strip()]
    goal = (paragraphs[0] if paragraphs else cleaned).strip()
    if len(goal) > _MAX_GOAL:
        goal = goal[:_MAX_GOAL].rstrip() + "…"

    constraints: list[str] = []
    seen: set[str] = set()
    for raw_line in re.split(r"[\r\n]+", cleaned):
        line = raw_line.strip().lstrip("-*•0123456789.、) ").strip()
        if not line or len(line) > _MAX_CONSTRAINT_LEN * 2:
            continue
        lowered = line.lower()
        if not any(marker in lowered or marker in line for marker in _CONSTRAINT_MARKERS):
            continue
        trimmed = line[:_MAX_CONSTRAINT_LEN]
        if trimmed in seen or trimmed == goal:
            continue
        seen.add(trimmed)
        constraints.append(trimmed)
        if len(constraints) >= _MAX_CONSTRAINTS:
            break
    return TaskCard(goal=goal, constraints=constraints)


def from_state(state: dict[str, Any]) -> TaskCard:
    """读 state 里的任务卡（没有就空对象，调用方不必判 None）。"""
    raw = state.get("task_card") or {}
    if not isinstance(raw, dict):
        return TaskCard()
    constraints = raw.get("constraints") or []
    return TaskCard(
        goal=str(raw.get("goal") or ""),
        constraints=[str(item) for item in constraints if str(item).strip()],
    )


def build_from_messages(messages: list[Any]) -> TaskCard:
    """取第一条人类消息作为任务卡来源（进图之前拼历史时调用）。"""
    for message in messages:
        if getattr(message, "type", "") == "human":
            content = getattr(message, "content", "")
            if isinstance(content, str):
                return extract(content)
            if isinstance(content, list):
                texts = [str(part.get("text") or "") for part in content
                         if isinstance(part, dict) and part.get("type") == "text"]
                return extract("".join(texts))
    return TaskCard()
