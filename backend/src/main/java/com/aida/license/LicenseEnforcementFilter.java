package com.aida.license;

import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 只读降级拦截（M5-P6，{@code aida.license.enforced=true} 时生效）。
 *
 * <p>规则：未授权时放行全部读请求（GET/HEAD/OPTIONS）与白名单路径
 * （登录、授权管理、健康检查、内部回调），其余一律 403 + 70001。
 * 放行登录是必须的——否则用户连"去激活"的页面都进不去。</p>
 *
 * <p>为什么放在过滤器而不是 AOP：只读是"整个部署形态"的约束，
 * 逐个接口加注解一定会漏；过滤器只需要维护一份白名单。</p>
 */
@Component
@ConditionalOnProperty(prefix = "aida.license", name = "enforced", havingValue = "true")
public class LicenseEnforcementFilter extends OncePerRequestFilter {

    private static final String[] WHITELIST = {
            "/api/v1/auth/",
            "/api/v1/license",
            "/api/v1/system/",
            "/internal/",
            "/actuator/",
            "/error"
    };

    private final LicenseService licenseService;
    private final ObjectMapper objectMapper;

    public LicenseEnforcementFilter(LicenseService licenseService, ObjectMapper objectMapper) {
        this.licenseService = licenseService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (HttpMethod.GET.matches(request.getMethod())
                || HttpMethod.HEAD.matches(request.getMethod())
                || HttpMethod.OPTIONS.matches(request.getMethod())
                || whitelisted(request.getRequestURI())
                || !licenseService.readOnly()) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(ErrorCode.LICENSE_REQUIRED.httpStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), Result.fail(ErrorCode.LICENSE_REQUIRED));
    }

    private static boolean whitelisted(String uri) {
        if (uri == null) {
            return false;
        }
        for (String prefix : WHITELIST) {
            if (uri.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
