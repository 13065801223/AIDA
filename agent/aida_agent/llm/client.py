"""模型客户端：只做 OpenAI 兼容（SPEC §3.4）。

一次性配置三项——``baseUrl`` / ``apiKey`` / ``model``，外加可选 ``temperature``、
``maxTokens``。/v1/chat/completions 语义统一，不写 per-provider 适配类。

两类用途（``purpose``）：
- ``chat``：主循环，带工具绑定与流式；
- ``utility``：压缩摘要、会话标题等杂活，可用更便宜的小模型（如本地 qwen3:4b）。
"""

from __future__ import annotations

from dataclasses import dataclass

from langchain_openai import ChatOpenAI

from ..config import settings

# 本地模型（Ollama/vLLM）常不校验 key，但 openai SDK 拒绝空串，用一个哨兵占位。
_EMPTY_KEY_SENTINEL = "not-required"


@dataclass(slots=True)
class ModelSpec:
    """一次 run 使用的模型参数，由 backend 从 model_provider 表解密后下发。"""

    base_url: str
    model: str
    api_key: str = ""
    temperature: float = 0.3
    max_tokens: int = 0
    # M3.5：图片能力。由 backend 读 model_provider.extra.vision 后下发。
    #   vision=True           → 明确支持（P-1 探测或人工标记）
    #   vision_state=""       → 未确认：**照常发图**，由厂商端点裁决（400 也比"功能被禁用"好）
    #   vision_state=UNSUPPORTED → 才降级成文本说明
    vision: bool = False
    vision_state: str = ""

    @property
    def supports_images(self) -> bool:
        return self.vision or not self.vision_state

    @classmethod
    def from_payload(cls, payload: dict | None) -> "ModelSpec":
        data = payload or {}
        base_url = str(data.get("baseUrl") or settings.llm_base_url or "").strip()
        model = str(data.get("model") or settings.llm_model or "").strip()
        api_key = str(data.get("apiKey") or settings.llm_api_key or "")
        if not base_url or not model:
            raise ValueError("模型配置缺失：baseUrl 与 model 均为必填")
        temperature = data.get("temperature")
        max_tokens = data.get("maxTokens")
        return cls(
            base_url=base_url,
            model=model,
            api_key=api_key,
            temperature=float(settings.llm_temperature if temperature is None else temperature),
            max_tokens=int(max_tokens or settings.llm_max_tokens or 0),
            vision=bool(data.get("vision")),
            vision_state=str(data.get("visionState") or "").upper(),
        )

    def masked(self) -> str:
        """日志用：永不打印完整 key。"""
        key = self.api_key or ""
        if len(key) <= 8:
            return "sk-***"
        return f"{key[:3]}***{key[-4:]}"


def build_chat_model(spec: ModelSpec, *, streaming: bool = True) -> ChatOpenAI:
    kwargs: dict = {
        "model": spec.model,
        "base_url": spec.base_url,
        "api_key": spec.api_key or _EMPTY_KEY_SENTINEL,
        "temperature": spec.temperature,
        "streaming": streaming,
        "timeout": settings.llm_timeout_sec,
        # 模型网关偶发 5xx 时重试一次即可；重试太多会把一次对话拖成几分钟
        "max_retries": 1,
        # 不显式打开，OpenAI 兼容端点默认不回 usage（langchain 只在官方 base_url
        # 下自动开），结果是 token 记账恒为 0、maxTokens 预算永远不触发。
        "stream_usage": settings.llm_stream_usage,
    }
    if spec.max_tokens > 0:
        kwargs["max_tokens"] = spec.max_tokens
    return ChatOpenAI(**kwargs)
