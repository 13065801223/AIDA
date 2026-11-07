package com.aida.health;

import com.aida.config.AidaProperties;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Qdrant 连通性探测（M0 只验证"能连上"，不建 collection、不写业务）。
 *
 * <p>actuator 里显示为 {@code qdrant}。地址来自 AIDA_QDRANT_URL。</p>
 */
@Component("qdrant")
public class QdrantHealthIndicator implements HealthIndicator {

    private final AidaProperties.Infra.Probe probe;

    public QdrantHealthIndicator(AidaProperties props) {
        this.probe = props.getInfra().getProbe();
    }

    @Override
    public Health health() {
        if (!probe.isEnabled()) {
            return Health.up().withDetail("probe", "disabled").build();
        }
        if (probe.getQdrantUrl() == null || probe.getQdrantUrl().isBlank()) {
            return Health.unknown().withDetail("probe", "not-configured").build();
        }
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(probe.getTimeoutMs()))
                .build();
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(trim(probe.getQdrantUrl()) + "/readyz"))
                .timeout(Duration.ofMillis(probe.getTimeoutMs()))
                .GET();
        if (probe.getQdrantApiKey() != null && !probe.getQdrantApiKey().isBlank()) {
            builder.header("api-key", probe.getQdrantApiKey());
        }
        try {
            HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            boolean ok = response.statusCode() / 100 == 2;
            Health.Builder health = ok ? Health.up() : Health.down();
            return health.withDetail("status", response.statusCode()).build();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Health.down().withDetail("error", "interrupted").build();
        } catch (Exception ex) {
            return Health.down().withDetail("error", ex.getClass().getSimpleName() + ": " + ex.getMessage()).build();
        }
    }

    private String trim(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
