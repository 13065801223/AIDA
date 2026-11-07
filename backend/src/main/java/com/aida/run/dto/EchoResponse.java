package com.aida.run.dto;

/**
 * POST /api/v1/echo 的返回：只给 runId，消息体本身走 SSE。
 */
public record EchoResponse(String runId) {
}
