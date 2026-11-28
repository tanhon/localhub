package com.localhub.auth.config;

import com.localhub.user.domain.AppUser;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证密码组件的注册、哈希校验及实体误序列化时的密码保护
 */
class PasswordConfigurationTest {

    @Test
    void passwordEncoder_shouldBeAvailableForConstructorInjection() {
        try (var context = new AnnotationConfigApplicationContext(PasswordConfiguration.class)) {
            assertNotNull(context.getBean(PasswordEncoder.class));
        }
    }

    @Test
    void encode_shouldVerifyOriginalPasswordButRejectAnotherPassword() {
        PasswordEncoder encoder = new PasswordConfiguration().passwordEncoder();
        String rawPassword = "LocalHub-Test!21";

        String hash = encoder.encode(rawPassword);

        assertNotEquals(rawPassword, hash);
        assertTrue(encoder.matches(rawPassword, hash));
        assertFalse(encoder.matches("Wrong-Password!21", hash));
    }

    @Test
    void encode_shouldUseDifferentSaltsForTheSamePassword() {
        PasswordEncoder encoder = new PasswordConfiguration().passwordEncoder();
        String rawPassword = "LocalHub-Test!21";

        String firstHash = encoder.encode(rawPassword);
        String secondHash = encoder.encode(rawPassword);

        assertNotEquals(firstHash, secondHash);
        assertTrue(encoder.matches(rawPassword, firstHash));
        assertTrue(encoder.matches(rawPassword, secondHash));
    }

    @Test
    void serializeUser_shouldNeverIncludePasswordHash() {
        AppUser user = new AppUser();
        user.setId(7L);
        user.setDisplayName("测试用户");
        user.setPasswordHash("TEST-HASH-MUST-NOT-LEAK");

        var json = JsonMapper.builder().build().valueToTree(user);

        assertEquals(7L, json.get("id").asLong());
        assertFalse(json.has("passwordHash"));
        assertFalse(json.toString().contains("TEST-HASH-MUST-NOT-LEAK"));
    }
}
