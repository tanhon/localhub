package com.localhub.auth.config;

import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import tools.jackson.databind.json.JsonMapper;


import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 配置JWT认证、个人接口访问和管理端ADMIN角色规则
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RefreshTokenProperties.class)
public class SecurityConfiguration {


    /**
     * 创建JWT安全过滤链
     *
     * @param http       HTTP安全配置构建器
     * @param jwtDecoder 已配置的JWT验签组件
     * @param jsonMapper 应用统一的JSON序列化组件
     * @param jwtAuthenticationConverter 将已验证JWT中的角色转换为权限的组件
     * @return 请求安全过滤链
     * @throws Exception 安全配置构建失败时抛出
     */
    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            AccountJwtDecoder jwtDecoder,
            JsonMapper jsonMapper,
            JwtAuthenticationConverter jwtAuthenticationConverter
    ) throws Exception {

        // 统一处理认证失败，区分无效令牌与认证服务故障
        AuthenticationEntryPoint authenticationFailure =
                (request, response, exception) -> {
                    if(exception instanceof AuthenticationServiceException){
                        writeError(response, jsonMapper, ErrorCode.SERVICE_UNAVAILABLE);
                        return;
                    }

                    response.setHeader(
                            HttpHeaders.WWW_AUTHENTICATE,
                            "Bearer"
                    );
                    writeError(response, jsonMapper, ErrorCode.UNAUTHORIZED);
                };

        // 已经认证，但当前不允许访问该接口，返回统一的403响应
        AccessDeniedHandler forbidden =
                (request, response, exception) ->
                        writeError(response, jsonMapper, ErrorCode.FORBIDDEN);

        var paths = PathPatternRequestMatcher.withDefaults();
        var refreshCookieEndpoints = new OrRequestMatcher(
                paths.matcher(HttpMethod.POST, "/api/auth/refresh"),
                paths.matcher(HttpMethod.POST, "/api/auth/refresh/logout"));
        var transactionalWrites = new OrRequestMatcher(
                paths.matcher(HttpMethod.POST, "/api/reservations"),
                paths.matcher(HttpMethod.POST, "/api/reservations/{id}/cancel"),
                paths.matcher(HttpMethod.POST, "/api/waitlists"),
                paths.matcher(HttpMethod.POST, "/api/waitlists/{id}/cancel"),
                paths.matcher(HttpMethod.POST, "/api/agent-actions/{actionId}/confirm"));
        var standard = jwtManager(jwtDecoder, jwtAuthenticationConverter);
        var transactional = jwtManager(jwtDecoder::decodeForTransactionalWrite, jwtAuthenticationConverter);
        var defaultBearerResolver = new DefaultBearerTokenResolver();

        http
                // 当前仅使用显式携带的Bearer令牌，不使用Cookie身份认证
                .csrf(csrf -> csrf.disable())

                // 不通过HttpSession保存登录身份
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )

                // 使用自己的JSON登录接口，不启用表单或Basic登录
                .formLogin(form -> form.disable())
                .httpBasic(basic -> basic.disable())

                // 不启用默认Session退出，使用自定义JWT撤销接口
                .logout(logout -> logout.disable())

                .authorizeHttpRequests(authorize -> authorize
                        // 注册、登录和刷新令牌 Cookie 端点不要求已有 JWT，仅放行准确的 POST 路径
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/auth/login",
                                "/api/auth/register"
                        ).permitAll()
                        .requestMatchers(refreshCookieEndpoints).permitAll()

                        // 已有的公开查询接口
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/categories",
                                "/api/venues",
                                "/api/activities",
                                "/api/activities/*",
                                "/actuator/health"
                        ).permitAll()

                        // 个人查询必须先认证，资源归属仍由Service和SQL按用户ID检查
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/auth/me",
                                "/api/hot-sessions/*/commands/*",
                                "/api/reservations",
                                "/api/reservations/*",
                                "/api/waitlists",
                                "/api/agent-actions/*",
                                "/api/notifications",
                                "/api/notifications/unread-count"
                        ).authenticated()

                        .requestMatchers(transactionalWrites).authenticated()

                        // 只开放已从JWT取得用户身份的操作，按实际Controller路径逐项匹配
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/hot-sessions/*/commands",
                                "/api/agent-actions",
                                "/api/agent-actions/*/reject",
                                "/api/notifications/*/read",
                                "/api/auth/logout"
                        ).authenticated()

                        // 活动与场次管理允许主办方与管理员访问，主办方的资源归属由 Service 层按 creatorId 强制隔离
                        .requestMatchers(
                                "/api/admin/activities",
                                "/api/admin/activities/**"
                        ).hasAnyRole("ADMIN", "ORGANIZER")

                        // 其余管理端接口严格要求系统管理员角色，普通用户和主办方均不可访问
                        .requestMatchers(
                                "/api/admin/**"
                        ).hasRole("ADMIN")

                        // 其他未声明的路径默认拒绝，不扩大开放整个认证命名空间
                        .anyRequest().denyAll()
                )

                // 使用框架提供的Bearer认证过滤器和现有验签组件；刷新令牌 Cookie 端点跳过 Bearer 解析
                .oauth2ResourceServer(resourceServer -> resourceServer
                        .bearerTokenResolver(request ->
                                refreshCookieEndpoints.matches(request)
                                        ? null
                                        : defaultBearerResolver.resolve(request))
                        .authenticationManagerResolver(request ->
                                transactionalWrites.matches(request) ? transactional : standard)
                        .authenticationEntryPoint(authenticationFailure)
                        .accessDeniedHandler(forbidden)
                        .withObjectPostProcessor(
                                new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
                                    @Override
                                    public <O extends BearerTokenAuthenticationFilter>
                                    O postProcess(O filter) {
                                        // 认证失败时，把当前请求、响应对象和认证异常交给authenticationFailure处理
                                        filter.setAuthenticationFailureHandler(
                                                authenticationFailure::commence
                                        );
                                        return filter;
                                    }
                                }
                        )
                )

                // 处理访问规则检查阶段的认证与权限异常
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(authenticationFailure)
                        .accessDeniedHandler(forbidden)
                );

        return http.build();
    }


    private AuthenticationManager jwtManager(JwtDecoder decoder, JwtAuthenticationConverter converter) {
        var provider = new JwtAuthenticationProvider(decoder);
        provider.setJwtAuthenticationConverter(converter);
        return provider::authenticate;
    }

    /**
     * 将已验证JWT中的角色转换为Spring Security权限
     *
     * @return JWT认证信息转换器
     */
    @Bean
    public JwtAuthenticationConverter jwtAuthenticationConverter() {
        // 把 roles 中的字符串转换成权限对象
        JwtGrantedAuthoritiesConverter authoritiesConverter =
                new JwtGrantedAuthoritiesConverter();

        // 从自定义的roles字段读取角色
        authoritiesConverter.setAuthoritiesClaimName("roles");
        authoritiesConverter.setAuthorityPrefix("ROLE_");

        // 把 JWT 身份和转换后的权限组合成认证对象
        JwtAuthenticationConverter authenticationConverter = new JwtAuthenticationConverter();

        authenticationConverter.setJwtGrantedAuthoritiesConverter(
                authoritiesConverter
        );

        return authenticationConverter;
    }



    /**
     * 将安全异常写为项目统一的JSON响应
     *
     * @param response   HTTP响应
     * @param jsonMapper JSON序列化组件
     * @param errorCode  项目错误码
     * @throws IOException 响应写入失败时抛出
     */
    private void writeError(
            HttpServletResponse response,
            JsonMapper jsonMapper,
            ErrorCode errorCode
    ) throws IOException {
        response.setStatus(errorCode.getCode());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);

        jsonMapper.writeValue(
                response.getWriter(),
                ApiResponse.failure(
                        errorCode.getCode(),
                        errorCode.getDefaultMessage()
                )
        );
    }


}
