package com.localhub.auth.support;

import com.localhub.user.mapper.AppUserMapper;
import java.util.UUID;
import com.localhub.auth.config.JwtConfiguration;
import com.localhub.auth.config.RefreshTokenCookieSupport;
import com.localhub.auth.config.SecurityConfiguration;
import com.localhub.auth.service.RefreshTokenService;
import com.localhub.auth.service.TokenRevocationService;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;

/**
 * 为已迁移的MVC测试提供真实JWT过滤链，不连接数据库或读取本机密钥
 *
 * <p>authenticatedGet/Post默认签发用户1及USER角色，通知测试覆盖jwtUserId使用用户7
 * 未认证场景直接使用框架的get/post，失败时不打印令牌或请求响应
 */
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import({SecurityConfiguration.class, JwtConfiguration.class, RefreshTokenCookieSupport.class,
        JwtMvcTestSupport.FixedClockConfiguration.class})
public abstract class JwtMvcTestSupport {
    private static final Instant NOW = Instant.parse("2026-10-28T02:00:00Z");
    private static final String SECRET = newSecret();

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected JwtEncoder jwtEncoder;

    // 切片测试不访问MySQL，撤销服务的真实行为由独立单元与集成测试验证
    @MockitoBean
    protected AppUserMapper accountVersions;

    @MockitoBean
    protected TokenRevocationService tokenRevocationService;

    @MockitoBean
    protected RefreshTokenService refreshTokenService;

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64", () -> SECRET);
    }

    protected long jwtUserId() {
        return 1L;
    }

    /** 普通个人接口默认使用USER，管理端测试显式覆盖为ADMIN */
    protected List<String> jwtRoles() {
        return List.of("USER");
    }

    protected MockHttpServletRequestBuilder authenticatedGet(String path, Object... variables) {
        return withJwt(MockMvcRequestBuilders.get(path, variables));
    }

    protected MockHttpServletRequestBuilder authenticatedPost(String path, Object... variables) {
        return withJwt(MockMvcRequestBuilders.post(path, variables));
    }

    protected MockHttpServletRequestBuilder authenticatedPut(String path, Object... variables) {
        return withJwt(MockMvcRequestBuilders.put(path, variables));
    }

    protected MockHttpServletRequestBuilder authenticatedPatch(String path, Object... variables) {
        return withJwt(MockMvcRequestBuilders.patch(path, variables));
    }

    protected MockHttpServletRequestBuilder authenticatedDelete(String path, Object... variables) {
        return withJwt(MockMvcRequestBuilders.delete(path, variables));
    }

    private MockHttpServletRequestBuilder withJwt(MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION,
                "Bearer " + signedTokenForTest(jwtUserId(), jwtRoles()));
    }

    /** roles为null时模拟不含角色的旧令牌，只供测试构造边界场景 */
    protected String signedTokenForTest(long userId, List<String> roles) {
        var claims = JwtClaimsSet.builder().claim("auth_version", "0").issuer("localhub").subject(Long.toString(userId))
                .id(UUID.randomUUID().toString())
                .audience(List.of("localhub-api")).issuedAt(NOW).expiresAt(NOW.plusSeconds(900));
        if (roles != null) {
            claims.claim("roles", roles);
        }
        return jwtEncoder.encode(JwtEncoderParameters.from(claims.build())).getTokenValue();
    }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebSecurity
    public static final class FixedClockConfiguration {
        @Bean
        Clock applicationClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}
