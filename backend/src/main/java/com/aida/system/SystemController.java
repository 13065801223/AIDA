package com.aida.system;

import com.aida.common.Result;
import com.aida.config.AidaProperties;
import com.aida.system.dto.HealthResponse;
import com.aida.system.dto.SystemConfigResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/**
 * 系统级接口：健康检查与运行期配置，均免鉴权且不含敏感信息。
 */
@Tag(name = "系统")
@RestController
@RequestMapping("/api/v1/system")
public class SystemController {

    private static final String API_BASE = "/api/v1";
    private static final String APP_NAME = "AIDA";

    private final AidaProperties props;

    public SystemController(AidaProperties props) {
        this.props = props;
    }

    @Operation(summary = "健康检查（不鉴权）")
    @GetMapping("/health")
    public Result<HealthResponse> health() {
        return Result.ok(new HealthResponse("UP", props.getVersion(), Instant.now()));
    }

    @Operation(summary = "前端需要的非敏感配置")
    @GetMapping("/config")
    public Result<SystemConfigResponse> config() {
        return Result.ok(new SystemConfigResponse(
                APP_NAME,
                props.getVersion(),
                API_BASE,
                props.getRequestTimeoutMs(),
                props.getFeatures(),
                new SystemConfigResponse.SseInfo(props.getEcho().getHeartbeatSec()),
                new SystemConfigResponse.EchoInfo(props.getEcho().getCharDelayMs())
        ));
    }
}
