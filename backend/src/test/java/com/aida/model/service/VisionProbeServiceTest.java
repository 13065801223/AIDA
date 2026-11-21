package com.aida.model.service;

import com.aida.config.AidaProperties;
import com.aida.model.domain.VisionProbeImage;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 图片能力探测的判定口径（M3.5）。
 *
 * <p>这套判定决定"用户能不能发图"，所以三个分支都要锁住：
 * 读对=支持、读错=不支持、没测出来=UNKNOWN（**不能**写成不支持）。</p>
 *
 * <p>用 JDK 自带的 {@code com.sun.net.httpserver} 起临时端点，不引 MockWebServer。</p>
 */
class VisionProbeServiceTest {

    private HttpServer server;
    private String baseUrl;
    private VisionProbeService service;
    private VisionProbeImage.Probe sample;

    /** 端点行为：返回的 HTTP 状态与响应体。 */
    private volatile int status = 200;
    private volatile String body = "{}";

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        service = new VisionProbeService(mock(ModelProviderService.class), new ObjectMapper(),
                new AidaProperties());
        sample = new VisionProbeImage.Probe(new byte[]{1, 2, 3}, "A5D");
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private ModelProviderService.RuntimeModel model() {
        return new ModelProviderService.RuntimeModel("m1", baseUrl, "test-key", "some-vl-model",
                0.3, 0, null);
    }

    private static String answer(String text) {
        return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"" + text + "\"}}]}";
    }

    @Test
    @DisplayName("正确读出图上的字符 → SUPPORTED")
    void readsTheCharacters() {
        body = answer("A5D");

        assertThat(service.probe(model(), sample).state()).isEqualTo("SUPPORTED");
    }

    @Test
    @DisplayName("能返回文本但没读对（看不到图）→ UNSUPPORTED")
    void answersButCannotSee() {
        body = answer("抱歉，我无法查看图片中的内容。");

        VisionProbeService.Result result = service.probe(model(), sample);

        assertThat(result.state()).isEqualTo("UNSUPPORTED");
        assertThat(result.detail()).contains("没有读出");
    }

    @Test
    @DisplayName("端点明确拒绝图片（4xx 提到 image/content）→ UNSUPPORTED")
    void rejectsImageInput() {
        status = 400;
        body = "{\"error\":{\"message\":\"Invalid content type: image_url is not supported\"}}";

        assertThat(service.probe(model(), sample).state()).isEqualTo("UNSUPPORTED");
    }

    @Test
    @DisplayName("401/限流这类 4xx 只算没测出来，不能写成\"不支持\"")
    void authErrorIsInconclusive() {
        status = 401;
        body = "{\"error\":{\"message\":\"Invalid API key provided\"}}";

        VisionProbeService.Result result = service.probe(model(), sample);

        assertThat(result.state()).isEqualTo("UNKNOWN");
        assertThat(result.conclusive()).isFalse();
    }

    @Test
    @DisplayName("2xx 但正文为空（思考模型把预算用在推理上）→ UNKNOWN，不能判成不支持")
    void emptyAnswerIsInconclusive() {
        body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\"},"
                + "\"finish_reason\":\"length\"}]}";

        VisionProbeService.Result result = service.probe(model(), sample);

        assertThat(result.state()).isEqualTo("UNKNOWN");
        assertThat(result.detail()).contains("空内容");
    }

    @Test
    @DisplayName("正文为空但 reasoning_content 读出字符 → SUPPORTED（思考模型常见）")
    void readsFromReasoningContent() {
        body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                + "\"reasoning_content\":\"图中字符是 A5D\"}}]}";

        assertThat(service.probe(model(), sample).state()).isEqualTo("SUPPORTED");
    }

    @Test
    @DisplayName("端点连不上 → UNKNOWN（环境问题不是模型能力）")
    void connectionFailureIsInconclusive() {
        server.stop(0);
        server = null;

        VisionProbeService.Result result = service.probe(model(), sample);

        assertThat(result.state()).isEqualTo("UNKNOWN");
        assertThat(result.detail()).containsAnyOf("不可达", "Connection", "Connect");
    }

    @Test
    @DisplayName("baseUrl 缺失 → UNKNOWN，不发请求")
    void missingBaseUrl() {
        ModelProviderService.RuntimeModel broken = new ModelProviderService.RuntimeModel(
                "m2", "", "k", "m", 0.3, 0, null);

        assertThat(service.probe(broken, sample).state()).isEqualTo("UNKNOWN");
    }
}
