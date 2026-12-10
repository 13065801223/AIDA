package com.aida.config;

import com.aida.auth.JwtAuthenticationFilter;
import com.aida.common.ErrorCode;
import com.aida.common.Result;
import com.aida.internal.InternalAuthFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.util.StringUtils;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

/**
 * 鉴权骨架：无状态 JWT + 白名单放行 + 统一 401/403 JSON。
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    /** 永远免鉴权的路径：健康检查、运行期配置、登录、OpenAPI 文档。 */
    private static final String[] PUBLIC_PATHS = {
            "/api/v1/system/health",
            "/api/v1/system/config",
            "/api/v1/auth/login",
            // 首次初始化与"记住此设备"：前者只在"库里没有账号"时有意义，
            // 后者要拿本机文件 + 硬件指纹，二者都不吃用户 JWT
            "/api/v1/auth/setup",
            "/api/v1/auth/device",
            "/actuator/health",
            "/actuator/health/**",
            "/actuator/info",
            "/v3/api-docs/**",
            "/swagger-ui/**",
            "/swagger-ui.html",
            "/error"
    };

    private final AidaProperties props;
    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final InternalAuthFilter internalAuthFilter;
    private final ObjectMapper objectMapper;

    public SecurityConfig(AidaProperties props, JwtAuthenticationFilter jwtAuthenticationFilter,
                          InternalAuthFilter internalAuthFilter, ObjectMapper objectMapper) {
        this.props = props;
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
        this.internalAuthFilter = internalAuthFilter;
        this.objectMapper = objectMapper;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(Customizer.withDefaults())
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    // SSE 用的是 Servlet 异步：请求结束时容器会用 ASYNC 派发再回到过滤器链，
                    // 此时安全上下文已经结束，若不单独放行会抛 AccessDenied——而响应体
                    // 早已提交，客户端只看到"连接被对端关闭"。鉴权已经在最初的 REQUEST
                    // 派发时做过了，ASYNC 只是把同一份响应收尾。
                    auth.dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll();
                    auth.requestMatchers(PUBLIC_PATHS).permitAll();
                    // 桌面版由后端托管前端（M5-P6）：SHELL 必须先拿到 index.html 才能渲染登录页，
                    // 静态资源本身不含数据，真正的数据接口仍然逐个鉴权
                    auth.requestMatchers("/", "/index.html", "/favicon.ico", "/config.json").permitAll();
                    auth.requestMatchers("/assets/**").permitAll();
                    // /internal/** 不走用户 JWT：由 InternalAuthFilter 用内部令牌 + 回环来源校验
                    auth.requestMatchers("/internal/**").permitAll();
                    if (props.getSecurity().isEchoPermitAll()) {
                        // M0 骨架专用：仅放开 SSE 回显两个接口
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/echo").permitAll();
                        auth.requestMatchers(HttpMethod.GET, "/api/v1/echo/*/stream").permitAll();
                    }
                    auth.anyRequest().authenticated();
                })
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, e) ->
                                writeError(response, ErrorCode.UNAUTHORIZED))
                        .accessDeniedHandler((request, response, e) ->
                                writeError(response, ErrorCode.FORBIDDEN)))
                // 内部令牌过滤器要在 JWT 之前：内部调用没有用户令牌，先判它再判用户
                .addFilterBefore(internalAuthFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    /**
     * 跨域只对显式配置的来源放开（SPEC §10 零硬编码：来源来自 AIDA_CORS_ORIGINS）。
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        String origins = props.getSecurity().getCorsAllowedOrigins();
        if (StringUtils.hasText(origins)) {
            CorsConfiguration config = new CorsConfiguration();
            config.setAllowedOrigins(Arrays.stream(origins.split(","))
                    .map(String::trim)
                    .filter(StringUtils::hasText)
                    .toList());
            config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
            config.setAllowedHeaders(List.of("*"));
            config.setExposedHeaders(List.of("X-Trace-Id"));
            config.setAllowCredentials(true);
            config.setMaxAge(3600L);
            source.registerCorsConfiguration("/api/**", config);
        }
        return source;
    }

    private void writeError(HttpServletResponse response, ErrorCode code) {
        try {
            response.setStatus(code.httpStatus());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            objectMapper.writeValue(response.getWriter(), Result.fail(code));
        } catch (Exception ignored) {
            // 响应已提交时无处可写，交由访问日志兜底
        }
    }
}
