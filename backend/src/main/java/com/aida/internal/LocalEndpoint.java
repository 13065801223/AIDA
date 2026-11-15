package com.aida.internal;

import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.boot.web.server.WebServer;

/**
 * 后端自己的回环地址。
 *
 * <p>agent 需要回调后端做权限判定（SPEC §8.4 判定权在 Java）。地址不写死在配置里：
 * 端口可能由启动器动态分配（desktop profile），所以从当前 WebServer 实例取真实端口。
 * 主机固定 {@code 127.0.0.1}——agent 只在回环内，回调绝不出网。</p>
 */
@Component
public class LocalEndpoint {

    private static final String LOOPBACK = "127.0.0.1";

    private final ApplicationContext context;
    private final Environment environment;
    private volatile String cached;

    public LocalEndpoint(ApplicationContext context, Environment environment) {
        this.context = context;
        this.environment = environment;
    }

    public String baseUrl() {
        String value = cached;
        if (value != null) {
            return value;
        }
        int port = 0;
        if (context instanceof WebServerApplicationContext web) {
            WebServer server = web.getWebServer();
            port = server == null ? 0 : server.getPort();
        }
        if (port <= 0) {
            Integer configured = environment.getProperty("server.port", Integer.class);
            port = configured == null ? 0 : configured;
        }
        value = "http://" + LOOPBACK + ":" + port;
        cached = value;
        return value;
    }
}
