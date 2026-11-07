package com.aida.run;

import java.util.Map;

/**
 * 一条 run 事件：seq 即 SSE 帧的 {@code id:}，断线续传靠 lastEventId > seq 补发（SPEC §5.2）。
 */
public record RunEvent(long seq, String type, Map<String, Object> data) {
}
