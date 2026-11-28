"""agent → backend 的技能全文读取。

为什么不让 backend 把技能文件直接写到 agent 的磁盘：桌面版同机、server 版不同机。
让 agent 按需来取（并自己落盘给 bash 用）只有一条代码路径，两种拓扑都能跑——
与 M3 附件取文件是同一个思路（ADR-0004）。

和 DecisionClient 一样，只接受回环地址：内部链路不出网。
"""

from __future__ import annotations

import logging
from typing import Any

import httpx

from ..config import settings
from .client import INTERNAL_TOKEN_HEADER, is_loopback_base

logger = logging.getLogger(__name__)


class SkillClient:
    def __init__(self, base_url: str, token: str, user_id: str,
                 timeout: float | None = None) -> None:
        self._base_url = base_url.rstrip("/")
        self._token = token
        self._user_id = user_id or ""
        self._timeout = timeout or 20.0

    @classmethod
    def from_request(cls, callback_base: str | None, user_id: str) -> "SkillClient | None":
        base = (callback_base or settings.backend_base_url or "").strip()
        if not base or not user_id:
            return None
        if not is_loopback_base(base):
            logger.error("拒绝非回环的技能回调地址：%s", base)
            return None
        return cls(base, settings.backend_token, user_id)

    async def fetch(self, name: str) -> dict[str, Any] | None:
        """按名字取全文；取不到返回 None（调用方给模型一个可读的失败原因）。"""
        if not name:
            return None
        url = f"{self._base_url}/internal/v1/skills/by-name/{httpx.URL(name).path or name}"
        try:
            async with httpx.AsyncClient(timeout=self._timeout) as client:
                response = await client.get(url, params={"userId": self._user_id},
                                            headers={INTERNAL_TOKEN_HEADER: self._token})
        except httpx.HTTPError as exc:
            logger.warning("技能读取失败（网络）：name=%s err=%s", name, exc)
            return None
        if response.status_code != 200:
            logger.warning("技能读取失败：name=%s HTTP %s", name, response.status_code)
            return None
        try:
            body = response.json()
        except ValueError:
            return None
        if body.get("code") != 0:
            logger.info("技能不存在：name=%s msg=%s", name, body.get("message"))
            return None
        return body.get("data")
