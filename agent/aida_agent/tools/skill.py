"""``load_skill`` 的工具声明。

真正取全文的逻辑在 ``graph/nodes.py::_apply_skill``：它需要本轮 state
（用户选中的技能）与 conf（backend 技能客户端），这些在工具注册表的
``(args) -> ToolResult`` 签名里拿不到。所以这里只留 schema——
与 ``todo_write`` 同一种处理方式（"由节点处理的状态工具"）。

技能里的命令仍然由模型用 ``bash`` 执行，照样要过 Java 的权限判定，
没有第二条绕过路径。
"""

from __future__ import annotations

from typing import Any

SPEC: dict[str, Any] = {
    "type": "function",
    "function": {
        "name": "load_skill",
        "description": "加载一个技能的完整说明（系统提示里只列了名字和一句话描述）。"
                       "需要按技能里的步骤做事时先调用它。",
        "parameters": {
            "type": "object",
            "properties": {
                "name": {"type": "string", "description": "技能名，如 daily-report"},
            },
            "required": ["name"],
        },
    },
}
