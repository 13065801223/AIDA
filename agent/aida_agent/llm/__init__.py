"""LLM 层：OpenAI 兼容客户端、消息装配、提示词。"""

from __future__ import annotations

from .client import ModelSpec, build_chat_model
from .history import build_messages, environment_facts

__all__ = ["ModelSpec", "build_chat_model", "build_messages", "environment_facts"]
