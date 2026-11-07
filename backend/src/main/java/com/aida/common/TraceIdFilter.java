package com.aida.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * traceId 过滤器：贯穿 前端 → 后端(MDC) → agent(Header) 全链路。
 *
 * <p>前端可自带 X-Trace-Id；缺失则由后端生成 ULID。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(TraceIdFilter.class);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String traceId = request.getHeader(TraceIdHolder.HEADER);
        if (!StringUtils.hasText(traceId) || traceId.length() > 64) {
            traceId = TraceIdHolder.newTraceId();
        }
        TraceIdHolder.bind(traceId);
        response.setHeader(TraceIdHolder.HEADER, traceId);
        long startedAt = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            long costMs = (System.nanoTime() - startedAt) / 1_000_000;
            log.info("{} {}{} -> {} ({}ms)", request.getMethod(), request.getRequestURI(),
                    StringUtils.hasText(request.getQueryString()) ? "?" + request.getQueryString() : "",
                    response.getStatus(), costMs);
            TraceIdHolder.clear();
        }
    }
}
