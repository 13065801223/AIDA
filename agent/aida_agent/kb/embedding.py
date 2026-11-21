"""Embedding 客户端：OpenAI 兼容 `/v1/embeddings`，批量 + 重试。

为什么自己写而不是用 langchain 的 `OpenAIEmbeddings`：
- 批量大小、重试次数、超时都要可配置（SPEC §12.2：64 条/批、失败重试 3 次）；
- 只需要一个"文本→向量"的函数，不需要 langchain 的缓存/异步桥接层；
- 维度必须校验：维度不一致时 Qdrant 会直接拒绝写入，报错信息却很难懂。
"""

from __future__ import annotations

import asyncio
import json
import logging

logger = logging.getLogger(__name__)


class EmbeddingError(Exception):
    """embedding 调用失败（重试耗尽或端点返回非法数据）。"""


# 连接类错误（端口没开、域名解析不了）：重试只是在原地等，用户白等几秒还多几条告警。
# 用类名判断而不是 isinstance：调用方可能传进各种 OpenAI/httpx 版本的异常对象。
_UNREACHABLE_HINTS = ("APIConnectionError", "ConnectError", "ConnectionError",
                      "NewConnectionError")


def _is_unreachable(exc: BaseException) -> bool:
    name = type(exc).__name__
    return any(hint in name for hint in _UNREACHABLE_HINTS)


class Embedder:
    def __init__(self, base_url: str, api_key: str, model: str, dim: int,
                 batch_size: int = 64, retries: int = 3, timeout_sec: int = 60,
                 client=None):
        if not model:
            raise EmbeddingError("embedding 模型名称为空")
        self.model = model
        self.dim = int(dim or 0)
        self.batch_size = max(1, int(batch_size or 64))
        self.retries = max(1, int(retries or 3))
        # 允许注入客户端：单测不该去连真实端点（也不会偷偷发请求产生费用）
        self._client = client
        self._base_url = base_url
        self._api_key = api_key or "not-needed"
        self._timeout = timeout_sec

    def _client_or_create(self):
        if self._client is None:
            from openai import AsyncOpenAI

            self._client = AsyncOpenAI(
                base_url=self._base_url,
                api_key=self._api_key,
                timeout=self._timeout,
                max_retries=0,  # 重试策略由本类统一控制，避免两层重试叠加
            )
        return self._client

    async def close(self) -> None:
        if self._client is not None:
            try:
                await self._client.close()
            except Exception:  # noqa: BLE001
                pass
            self._client = None

    async def embed(self, texts: list[str]) -> list[list[float]]:
        if not texts:
            return []
        vectors: list[list[float]] = []
        for start in range(0, len(texts), self.batch_size):
            batch = [text if text and text.strip() else " " for text in texts[start:start + self.batch_size]]
            vectors.extend(await self._embed_batch(batch))
        return vectors

    async def embed_one(self, text: str) -> list[float]:
        result = await self.embed([text])
        return result[0]

    async def _embed_batch(self, batch: list[str]) -> list[list[float]]:
        last_error: Exception | None = None
        last_detail = ""
        for attempt in range(1, self.retries + 1):
            try:
                response = await self._client_or_create().embeddings.create(
                    model=self.model, input=batch)
                vectors = [list(item.embedding) for item in response.data]
                if len(vectors) != len(batch):
                    raise EmbeddingError(
                        f"embedding 返回条数不符：请求 {len(batch)}，返回 {len(vectors)}")
                for vector in vectors:
                    if self.dim and len(vector) != self.dim:
                        raise EmbeddingError(
                            f"embedding 维度 {len(vector)} 与配置 dim={self.dim} 不一致，"
                            "请检查 AIDA_KB_DIM 或模型设置")
                return vectors
            except EmbeddingError:
                raise
            except Exception as exc:  # noqa: BLE001 - 网络/限流/网关错误都重试
                last_error = exc
                last_detail = _describe(exc)
                if _is_unreachable(exc):
                    # 端点不可达：换一次也不会通，直接给出可执行的结论
                    raise EmbeddingError(
                        f"embedding 端点不可达（model={self.model} @ {self._base_url}）："
                        f"{last_detail}；连接类错误不重试") from exc
                logger.warning("embedding 第 %d/%d 次失败（%s @ %s，%d 条输入）：%s",
                               attempt, self.retries, self.model, self._base_url, len(batch),
                               last_detail)
                if attempt < self.retries:
                    await asyncio.sleep(min(8.0, 1.5 * attempt))
        # 把"哪个模型、哪个端点、提供商原话"一起抛出去：
        # 只有 "Error code: 400" 时，人根本无从判断是模型名错、端点错还是参数不支持
        raise EmbeddingError(
            f"embedding 调用失败（model={self.model} @ {self._base_url}，"
            f"{len(batch)} 条输入，已重试 {self.retries} 次）：{last_detail or last_error}")


def _describe(exc: Exception) -> str:
    """把 SDK 异常压成一行可读信息：状态码 + 提供商返回体（截断）。"""
    status = getattr(exc, "status_code", None)
    body = getattr(exc, "body", None)
    if status is not None:
        text = ""
        if body is not None:
            try:
                text = body if isinstance(body, str) else json.dumps(body, ensure_ascii=False)
            except Exception:  # noqa: BLE001
                text = str(body)
        text = " ".join(text.split())[:300]
        return f"HTTP {status} {text}".strip()
    return f"{type(exc).__name__}: {exc}"
