package com.aida.internal;

import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.config.AidaProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 内部链路保护：{@code /internal/**} 只认 {@code X-Internal-Token}，且只接受回环来源。
 *
 * <p>两道条件缺一不可：</p>
 * <ol>
 *   <li>常量时间比较令牌（防时序侧信道）；</li>
 *   <li>来源必须是 127.0.0.1 / ::1——即使令牌泄露，公网也打不进来。</li>
 * </ol>
 *
 * <p>只处理 {@code /internal/} 前缀，其它请求原样放过，不影响 JWT 鉴权链路。</p>
 */
@Component
public class InternalAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(InternalAuthFilter.class);

    private static final String HEADER = "X-Internal-Token";
    private static final String PREFIX = "/internal/";

    private final AidaProperties props;
    private final ObjectMapper objectMapper;

    public InternalAuthFilter(AidaProperties props, ObjectMapper objectMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!isLoopback(request.getRemoteAddr())) {
            log.warn("拒绝非回环的内部调用：remote={} path={}", request.getRemoteAddr(), request.getRequestURI());
            writeUnauthorized(response);
            return;
        }
        String expected = props.getAgent().getInternalToken();
        String provided = request.getHeader(HEADER);
        if (expected == null || expected.length() < 32 || provided == null
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8))) {
            log.warn("内部凭证无效：path={} remote={}", request.getRequestURI(), request.getRemoteAddr());
            writeUnauthorized(response);
            return;
        }
        chain.doFilter(request, response);
    }

    private boolean isLoopback(String remoteAddr) {
        if (remoteAddr == null) {
            return false;
        }
        return "127.0.0.1".equals(remoteAddr) || "::1".equals(remoteAddr)
                || "0:0:0:0:0:0:0:1".equals(remoteAddr);
    }

    private void writeUnauthorized(HttpServletResponse response) throws IOException {
        response.setStatus(ErrorCode.UNAUTHORIZED.httpStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), Result.fail(ErrorCode.UNAUTHORIZED));
    }
}
