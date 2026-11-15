"""agent → backend 的内部判定客户端。

为什么要有这条调用：SPEC §8.1/§8.4 规定**判定权在 Java**（`PermissionEngine.decide()`
是单一入口，规则来自 perm_rule 表 + 内置默认）。agent 侧只在两种情况下自己下结论：
① 本地硬拒绝兜底（只能收紧）；② Java 不可达时按 DENY 处理（fail-closed）。

回调地址不从代码里取，而是 backend 在每次请求里用 ``X-AIDA-Callback-Base``
下发，且只接受回环地址——避免 agent 被诱导去连外部主机（SSRF）。
"""

from __future__ import annotations

import logging
import ipaddress
import urllib.parse
from dataclasses import dataclass

import httpx

from ..config import settings

logger = logging.getLogger(__name__)

CALLBACK_HEADER = "X-AIDA-Callback-Base"
INTERNAL_TOKEN_HEADER = "X-Internal-Token"

ALLOW = "ALLOW"
CONFIRM = "CONFIRM"
DENY = "DENY"


def is_loopback_base(base_url: str) -> bool:
    """只允许 127.0.0.0/8、::1、localhost —— 内部链路不出网。"""
    try:
        parsed = urllib.parse.urlparse(base_url)
    except ValueError:
        return False
    if parsed.scheme not in ("http", "https"):
        return False
    host = (parsed.hostname or "").strip().lower()
    if not host:
        return False
    if host in ("localhost",):
        return True
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


@dataclass(slots=True)
class Decision:
    level: str
    reason: str
    tool_call_id: str
    input_digest: str
    approval_id: str | None = None
    expires_at: str | None = None

    @property
    def needs_approval(self) -> bool:
        return self.level == CONFIRM and bool(self.approval_id)


class DecisionClient:
    """一次 run 内复用同一个 httpx.AsyncClient（省 TLS/连接开销）。"""

    def __init__(self, base_url: str, token: str, timeout: float | None = None):
        self._base_url = base_url.rstrip("/")
        self._token = token
        self._timeout = timeout or settings.decision_timeout_sec

    @classmethod
    def from_request(cls, callback_base: str | None, trace_id: str | None = None) -> "DecisionClient | None":
        base = (callback_base or settings.backend_base_url or "").strip()
        if not base:
            return None
        if not is_loopback_base(base):
            logger.error("拒绝非回环的回调地址：%s", base)
            return None
        return cls(base, settings.backend_token)

    async def decide(
        self,
        *,
        run_id: str,
        session_id: str,
        tool_call_id: str,
        tool_name: str,
        tool_input: dict,
        digest: str,
        estimated_level: str,
        estimated_reason: str,
        entry: str = "WEB",
    ) -> Decision:
        payload = {
            "runId": run_id,
            "sessionId": session_id,
            "toolCallId": tool_call_id,
            "toolName": tool_name,
            "input": tool_input,
            "inputDigest": digest,
            "estimatedLevel": estimated_level,
            "estimatedReason": estimated_reason,
            "entry": entry,
        }
        url = f"{self._base_url}{settings.decision_path}"
        try:
            async with httpx.AsyncClient(timeout=self._timeout) as client:
                response = await client.post(
                    url, json=payload, headers={INTERNAL_TOKEN_HEADER: self._token}
                )
            response.raise_for_status()
            body = response.json()
        except (httpx.HTTPError, ValueError) as exc:
            # fail-closed：判定服务不可达时不执行任何有副作用的操作
            logger.error("权限判定请求失败，按 DENY 处理：%s", exc)
            return Decision(
                level=DENY,
                reason=f"权限判定服务不可达，已拒绝执行（{type(exc).__name__}）",
                tool_call_id=tool_call_id,
                input_digest=digest,
            )

        data = body.get("data") if isinstance(body, dict) else None
        if not isinstance(data, dict):
            logger.error("权限判定响应格式非法：%s", body)
            return Decision(
                level=DENY,
                reason="权限判定响应格式非法，已拒绝执行",
                tool_call_id=tool_call_id,
                input_digest=digest,
            )

        level = str(data.get("level") or DENY).upper()
        if level not in (ALLOW, CONFIRM, DENY):
            level = DENY
        return Decision(
            level=level,
            reason=str(data.get("reason") or ""),
            tool_call_id=str(data.get("toolCallId") or tool_call_id),
            input_digest=str(data.get("inputDigest") or digest),
            approval_id=(str(data["approvalId"]) if data.get("approvalId") else None),
            expires_at=str(data["expiresAt"]) if data.get("expiresAt") else None,
        )
