package com.aida.run;

import com.aida.common.Result;
import com.aida.common.TraceIdHolder;
import com.aida.run.dto.EchoRequest;
import com.aida.run.dto.EchoResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * SSE 回显接口（M0 验证链路用）。
 *
 * <p>真实会话链路是 {@code /api/v1/sessions/{id}/messages} + {@code /api/v1/runs/{runId}/events}，
 * M1 再接；M0 用 echo 把「浏览器 → Spring Boot → Python → SSE」先打通。</p>
 */
@Tag(name = "回显（M0 链路验证）")
@RestController
@RequestMapping("/api/v1/echo")
public class EchoController {

    private final EchoService echoService;

    public EchoController(EchoService echoService) {
        this.echoService = echoService;
    }

    @Operation(summary = "发起一次回显 run")
    @PostMapping
    public Result<EchoResponse> echo(@Valid @RequestBody EchoRequest request) {
        return Result.ok(new EchoResponse(echoService.start(request.text(), TraceIdHolder.current())));
    }

    @Operation(summary = "订阅回显事件流（支持 lastEventId 补发）")
    @GetMapping(value = "/{runId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable String runId,
                             @RequestParam(value = "lastEventId", required = false) String lastEventId,
                             @RequestHeader(value = "Last-Event-ID", required = false) String lastEventIdHeader) {
        long after = parseSeq(lastEventId != null ? lastEventId : lastEventIdHeader);
        return echoService.stream(runId, after, TraceIdHolder.current());
    }

    /**
     * 支持两种传法：查询参数 {@code lastEventId} 与 SSE 标准的 {@code Last-Event-ID} 头。
     */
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
