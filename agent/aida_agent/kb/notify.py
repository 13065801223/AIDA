"""agent → backend 的知识库回传（进度、切片、记忆）。

与权限判定一样只接受回环地址：内部链路不出网。区别是失败语义不同——
**进度可以丢**（只是界面少一次刷新），**切片正文不能丢**（丢了就是"文档 READY
但点开出处是空的"），所以 `chunks()` 失败会抛出，让整份解析重来。
"""

from __future__ import annotations

import logging

import httpx

from ..backend.client import INTERNAL_TOKEN_HEADER, is_loopback_base

logger = logging.getLogger(__name__)


class BackendNotifier:
    def __init__(self, base_url: str, token: str, timeout: float = 30.0):
        self._base_url = (base_url or "").rstrip("/")
        self._token = token
        self._timeout = timeout
        self._enabled = bool(self._base_url) and is_loopback_base(self._base_url)
        if self._base_url and not self._enabled:
            logger.error("拒绝非回环的回传地址：%s", self._base_url)

    @property
    def enabled(self) -> bool:
        return self._enabled

    async def progress(self, path: str, body: dict) -> None:
        if not self._enabled or not path:
            return
        try:
            async with httpx.AsyncClient(timeout=self._timeout) as client:
                await client.post(f"{self._base_url}{path}", json=body,
                                  headers={INTERNAL_TOKEN_HEADER: self._token})
        except Exception as exc:  # noqa: BLE001 - 进度丢一次不影响正确性
            logger.debug("进度回传失败（忽略）：%s", exc)

    async def chunks(self, path: str, body: dict) -> None:
        if not self._enabled or not path:
            raise RuntimeError("切片回传通道不可用（callbackBase 未下发或不是回环地址）")
        async with httpx.AsyncClient(timeout=max(30.0, self._timeout)) as client:
            response = await client.post(f"{self._base_url}{path}", json=body,
                                         headers={INTERNAL_TOKEN_HEADER: self._token})
        if response.status_code != 200:
            raise RuntimeError(f"切片回传失败：HTTP {response.status_code} {response.text[:200]}")

    async def memories(self, body: dict) -> None:
        if not self._enabled:
            return
        try:
            async with httpx.AsyncClient(timeout=self._timeout) as client:
                await client.post(f"{self._base_url}/internal/v1/memories", json=body,
                                  headers={INTERNAL_TOKEN_HEADER: self._token})
        except Exception as exc:  # noqa: BLE001
            logger.warning("记忆回传失败（忽略）：%s", exc)

    async def memory_hit(self, memory_id: str) -> None:
        if not self._enabled or not memory_id:
            return
        try:
            async with httpx.AsyncClient(timeout=10.0) as client:
                await client.post(f"{self._base_url}/internal/v1/memories/{memory_id}/hit",
                                  headers={INTERNAL_TOKEN_HEADER: self._token})
        except Exception as exc:  # noqa: BLE001
            logger.debug("记忆命中回传失败（忽略）：%s", exc)
