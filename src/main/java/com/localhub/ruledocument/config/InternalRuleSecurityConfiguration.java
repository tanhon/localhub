package com.localhub.ruledocument.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Configuration(proxyBeanMethods = false)
public class InternalRuleSecurityConfiguration {
    public static final String PATH = "/api/internal/rule-documents/active-snapshot";

    @Bean
    @Order(1)
    SecurityFilterChain internalRules(HttpSecurity http,
            @Value("${localhub.rule-sync.internal-token:}") String token) throws Exception {
        return http.securityMatcher(PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, PATH))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .addFilterBefore(new InternalTokenFilter(token), AuthorizationFilter.class)
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .build();
    }

    // 仅装配到上面的精确匹配链，避免作为 Servlet Filter 全局注册。
    static final class InternalTokenFilter extends OncePerRequestFilter {
        private final byte[] secret;

        InternalTokenFilter(String token) {
            secret = token.isBlank() ? new byte[0] : token.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if (secret.length == 0) {
                response.setStatus(503);
                return;
            }
            var headers = request.getHeaders("X-Internal-Token");
            if (!headers.hasMoreElements()
                    || !MessageDigest.isEqual(secret, headers.nextElement().getBytes(StandardCharsets.UTF_8))
                    || headers.hasMoreElements()) {
                response.setStatus(401);
                return;
            }
            chain.doFilter(request, response);
        }
    }
}
