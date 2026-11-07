package com.aida.system.dto;

import java.time.Instant;

/**
 * GET /api/v1/system/health 的响应体：{status, version, time}。
 */
public record HealthResponse(String status, String version, Instant time) {
}
