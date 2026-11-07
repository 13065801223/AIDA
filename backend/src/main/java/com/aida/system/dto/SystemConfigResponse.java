package com.aida.system.dto;

import java.util.Map;

/**
 * 前端运行期配置（非敏感）。前端先用 public/config.json 决定 apiBase，
 * 连上之后再用本结构补齐服务端开关（SPEC §10.3）。
 */
public record SystemConfigResponse(
        String appName,
        String version,
        String apiBase,
        long requestTimeout,
        Map<String, Boolean> features,
        SseInfo sse,
        EchoInfo echo
) {

    public record SseInfo(long heartbeatSec) {
    }

    public record EchoInfo(long charDelayMs) {
    }
}
