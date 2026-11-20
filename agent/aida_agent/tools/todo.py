"""会话内任务清单（M2 §1）。

``todo_write`` 与其它工具的区别：它**不碰这台电脑**，只改本 run 的 state，
所以：

- 不进 ``HANDLERS``（不执行任何 IO），由 ``tools`` 节点在调用前拦下来处理；
- 不需要审批（Java 侧登记为 ALLOW，判定链路仍然完整走一遍，不搞特例）；
- 每次调用提交**完整清单**（而不是增量），模型少一个"我漏了哪条"的出错面。

清单会注入系统提示词（见 ``nodes.agent``），所以模型每一步都知道自己做到哪了；
同时发 ``todo.updated`` 事件给前端任务面板。
"""

from __future__ import annotations

from typing import Any

from ..config import settings

PENDING = "pending"
IN_PROGRESS = "in_progress"
DONE = "done"
CANCELLED = "cancelled"

VALID_STATUS = (PENDING, IN_PROGRESS, DONE, CANCELLED)

# 注入系统提示词时最多展示的条目数：清单太长会挤掉真正有用的上下文
PROMPT_MAX_ITEMS = 12


def normalize(raw: Any) -> list[dict[str, str]]:
    """把模型给的清单收敛成统一结构，非法的条目直接丢弃而不是报错。

    模型偶尔会少给 id、把 status 写成中文、或塞进来一个字符串。这里全部容忍：
    任务清单是"给人看的进度"，因为它把整轮打挂没有意义。
    """
    if not isinstance(raw, list):
        return []
    items: list[dict[str, str]] = []
    seen: set[str] = set()
    for index, entry in enumerate(raw):
        if isinstance(entry, str):
            title, status, note = entry.strip(), PENDING, ""
            item_id = f"t{index + 1}"
        elif isinstance(entry, dict):
            title = str(entry.get("title") or entry.get("content") or "").strip()
            status = str(entry.get("status") or PENDING).strip().lower()
            note = str(entry.get("note") or entry.get("detail") or "").strip()
            item_id = str(entry.get("id") or f"t{index + 1}").strip()
        else:
            continue
        if not title:
            continue
        if status not in VALID_STATUS:
            status = PENDING
        if item_id in seen:
            item_id = f"t{index + 1}"
        seen.add(item_id)
        item = {"id": item_id, "title": title[:200], "status": status}
        if note:
            item["note"] = note[:300]
        items.append(item)
        if len(items) >= max(1, settings.todo_max_items):
            break
    return items


def progress(items: list[dict[str, str]]) -> dict[str, int]:
    total = len(items)
    done = sum(1 for item in items if item.get("status") == DONE)
    return {"done": done, "total": total}


def render_for_prompt(items: list[dict[str, str]]) -> str:
    """系统提示词里的清单片段。只在有清单时注入。"""
    if not items:
        return ""
    marks = {DONE: "[x]", IN_PROGRESS: "[>]", CANCELLED: "[-]", PENDING: "[ ]"}
    lines = ["## 当前任务清单（用 todo_write 更新进度，每完成一步立刻更新）"]
    for item in items[:PROMPT_MAX_ITEMS]:
        mark = marks.get(item.get("status", PENDING), "[ ]")
        note = f" — {item['note']}" if item.get("note") else ""
        lines.append(f"- {mark} {item['title']}{note}")
    if len(items) > PROMPT_MAX_ITEMS:
        lines.append(f"- …（共 {len(items)} 条，其余省略）")
    counts = progress(items)
    lines.append(f"进度：{counts['done']}/{counts['total']}")
    return "\n".join(lines)


def summary(items: list[dict[str, str]]) -> str:
    """回给模型的确认文本。"""
    if not items:
        return "任务清单已清空。"
    counts = progress(items)
    head = f"任务清单已更新：{counts['done']}/{counts['total']} 完成。"
    current = next((item for item in items if item.get("status") == IN_PROGRESS), None)
    if current:
        head += f" 当前进行中：{current['title']}。"
    return head


SPEC = {
    "type": "function",
    "function": {
        "name": "todo_write",
        "description": "维护本次任务的分步清单（不操作电脑）。提交完整清单，不是增量；"
                       "多步骤任务开始时先列出来，每完成一步立刻更新对应条目的状态。",
        "parameters": {
            "type": "object",
            "properties": {
                "todos": {
                    "type": "array",
                    "description": "完整清单（覆盖式提交）",
                    "items": {
                        "type": "object",
                        "properties": {
                            "id": {"type": "string", "description": "稳定标识，后续更新沿用同一个"},
                            "title": {"type": "string", "description": "一步一句话，可执行、可验证"},
                            "status": {
                                "type": "string",
                                "enum": list(VALID_STATUS),
                                "description": "pending / in_progress / done / cancelled",
                            },
                            "note": {"type": "string", "description": "可选备注（产物路径、失败原因）"},
                        },
                        "required": ["title", "status"],
                    },
                },
            },
            "required": ["todos"],
        },
    },
}
