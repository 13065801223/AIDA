package com.aida.mcp.domain;

/**
 * MCP 传输方式。
 *
 * <ul>
 *   <li>{@code STDIO}：起子进程，走 stdin/stdout（npx / node / uvx）；</li>
 *   <li>{@code HTTP}：Streamable HTTP（POST + 可选 SSE 响应），远程服务的主流形态；</li>
 *   <li>{@code SSE}：2024-11-05 的旧远程形态（GET 长连接 + POST 消息端点），兼容用。</li>
 * </ul>
 *
 * <p>存库用小写字符串，不存序号：加一种传输时不用改历史数据。</p>
 */
public enum McpTransport {

    STDIO,
    HTTP,
    SSE;

    /** 非法/空值保守退回 STDIO（配置写错时至少能跑本地工具）。 */
    public static McpTransport parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return STDIO;
        }
        return switch (raw.trim().toLowerCase()) {
            case "http", "streamablehttp", "streamable-http" -> HTTP;
            case "sse" -> SSE;
            default -> STDIO;
        };
    }

    public String value() {
        return name().toLowerCase();
    }
}
