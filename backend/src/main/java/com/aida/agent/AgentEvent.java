package com.aida.agent;

import java.util.Map;

/**
 * 从 Agent 侧 SSE 解析出的事件（与 SPEC §5.2 同构）。
 */
public record AgentEvent(String id, String type, Map<String, Object> data) {
}
