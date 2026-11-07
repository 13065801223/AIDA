package com.aida;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * AIDA backend 入口。
 *
 * <p>M0 只做骨架：健康检查、运行期配置下发、单用户登录、SSE 回显链路。</p>
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class AidaApplication {

    public static void main(String[] args) {
        SpringApplication.run(AidaApplication.class, args);
    }
}
