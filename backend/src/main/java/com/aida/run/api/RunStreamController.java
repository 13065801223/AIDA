package com.aida.run.api;

import com.aida.common.TraceIdHolder;
import com.aida.run.service.RunService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * run 事件流（SPEC §5.1 / §5.2 断线续传）。
 *
 * <p>补发入口同时接受查询参数 {@code lastEventId} 与 SSE 标准头
 * {@code Last-Event-ID}：浏览器原生 EventSource 只用后者，而
 * {@code fetch-event-source} 两者都能带，两个都支持才不会有"某端漏补"的坑。</p>
 */
@Tag(name = "Run 事件流")
@RestController
@RequestMapping("/api/v1/runs")
public class RunStreamController {

    private final RunService runService;

    public RunStreamController(RunService runService) {
        this.runService = runService;
    }

    @Operation(summary = "订阅/续订 run 事件流")
    @GetMapping(value = "/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String runId,
                             @RequestParam(value = "lastEventId", required = false) String lastEventId,
                             @RequestHeader(value = "Last-Event-ID", required = false) String lastEventIdHeader,
                             java.security.Principal principal) {
        // 跨用户订阅别人的事件流等于旁路读走全部工具输出，必须在开流之前挡掉
        runService.requireOwner(runId, principal == null ? null : principal.getName());
        long after = parseSeq(lastEventId != null ? lastEventId : lastEventIdHeader);
        return runService.subscribe(runId, after, TraceIdHolder.current());
    }

    private long parseSeq(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(raw.trim()));
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }
}
