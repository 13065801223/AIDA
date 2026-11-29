package com.aida.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 口令摘要器单独成一个配置类。
 *
 * <p>为什么不能放在 {@link SecurityConfig} 里：SecurityConfig 依赖
 * JwtAuthenticationFilter，而过滤器要判"当前角色是否仍有效"，于是依赖
 * UserDirectory，UserDirectory 又要 PasswordEncoder——三者绕成一个环，
 * Spring 启动直接拒绝。把它挪出来，环就断了（这比 {@code allow-circular-references}
 * 更干净：那个开关会让所有环都变成静默的）。</p>
 */
@Configuration
public class PasswordConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        // 强度用 BCrypt 默认值（cost 10）；摘要统一存 sys_user.password_hash
        return new BCryptPasswordEncoder();
    }
}
