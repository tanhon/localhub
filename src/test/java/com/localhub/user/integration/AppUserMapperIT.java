package com.localhub.user.integration;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.localhub.user.domain.AppUser;
import com.localhub.user.domain.AppUserStatus;
import com.localhub.user.domain.SystemRole;
import com.localhub.user.mapper.AppUserMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用真实MySQL验证登录需要的用户字段与枚举映射，测试数据在事务结束时回滚
 */
@Tag("integration")
@ActiveProfiles("local")
@Transactional
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "localhub.waitlist.maintenance.enabled=false",
                "localhub.waitlist.allocation.enabled=false",
                "localhub.outbox.processing.enabled=false"
        }
)
class AppUserMapperIT {

    private final JdbcTemplate jdbcTemplate;
    private final AppUserMapper userMapper;
    private final PasswordEncoder passwordEncoder;

    @Autowired
    AppUserMapperIT(JdbcTemplate jdbcTemplate, AppUserMapper userMapper,
                    PasswordEncoder passwordEncoder) {
        this.jdbcTemplate = jdbcTemplate;
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
    }

    @Test
    void selectByEmail_shouldReadDefaultRoleStatusAndCredentialFields() {
        String email = "auth-mapping-" + UUID.randomUUID() + "@example.com";
        String rawPassword = "Mapper-Test!21";
        String hash = passwordEncoder.encode(rawPassword);
        jdbcTemplate.update("""
                INSERT INTO app_user (email, password_hash, display_name)
                VALUES (?, ?, ?)
                """, email, hash, "认证映射测试");

        AppUser user = selectByEmail(email);

        assertNotNull(user);
        assertAll(
                () -> assertNotNull(user.getId()),
                () -> assertEquals(email, user.getEmail()),
                () -> assertEquals("认证映射测试", user.getDisplayName()),
                () -> assertEquals(hash, user.getPasswordHash()),
                () -> assertTrue(passwordEncoder.matches(rawPassword, user.getPasswordHash())),
                () -> assertEquals(SystemRole.USER, user.getSystemRole()),
                () -> assertEquals(AppUserStatus.ENABLED, user.getStatus()),
                () -> assertNotNull(user.getCreatedAt()),
                () -> assertNotNull(user.getUpdatedAt())
        );
    }

    @Test
    void selectByEmail_shouldPreserveDisabledAdminForServiceToCheck() {
        String email = "auth-disabled-" + UUID.randomUUID() + "@example.com";
        jdbcTemplate.update("""
                INSERT INTO app_user (email, password_hash, display_name, system_role, status)
                VALUES (?, ?, ?, 'ADMIN', 'DISABLED')
                """, email, passwordEncoder.encode("Mapper-Test!21"), "停用账号映射测试");

        AppUser user = selectByEmail(email);

        assertNotNull(user);
        assertEquals(SystemRole.ADMIN, user.getSystemRole());
        assertEquals(AppUserStatus.DISABLED, user.getStatus());
    }

    @Test
    void selectByEmail_shouldReturnNullForAnUnknownEmail() {
        assertNull(selectByEmail("auth-missing-" + UUID.randomUUID() + "@example.com"));
    }

    private AppUser selectByEmail(String email) {
        return userMapper.selectOne(new LambdaQueryWrapper<AppUser>()
                .eq(AppUser::getEmail, email));
    }
}
