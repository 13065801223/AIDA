package com.aida.config;

import jakarta.annotation.PreDestroy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 后台执行器：SSE 生产端跑在虚拟线程上，一个 run 一个线程，互不阻塞。
 */
@Configuration
@EnableScheduling
public class AsyncConfig {

    private ExecutorService runExecutor;

    @Bean(name = "aidaRunExecutor", destroyMethod = "")
    public ExecutorService aidaRunExecutor() {
        AtomicInteger counter = new AtomicInteger();
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "aida-run-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        this.runExecutor = Executors.newThreadPerTaskExecutor(factory);
        return this.runExecutor;
    }

    @PreDestroy
    public void shutdown() {
        if (runExecutor != null) {
            runExecutor.shutdown();
        }
    }
}
