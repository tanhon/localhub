package com.localhub.auth.service.impl;

import com.localhub.auth.config.RefreshTokenProperties;
import com.localhub.auth.domain.AuthRefreshFamily;
import com.localhub.auth.domain.AuthRefreshToken;
import com.localhub.auth.dto.IssuedRefreshSession;
import com.localhub.auth.dto.LoginResponse;
import com.localhub.auth.dto.RefreshOutcome;
import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.auth.mapper.AuthRefreshFamilyMapper;
import com.localhub.auth.mapper.AuthRefreshTokenMapper;
import com.localhub.auth.service.AuthService;
import com.localhub.auth.service.RefreshTokenService;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.user.domain.AppUser;
import com.localhub.user.domain.AppUserStatus;
import com.localhub.user.mapper.AppUserMapper;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;

/**
 * 基于 MySQL 持久化家族与历史哈希的刷新令牌实现，采用严格单次轮换与复用整链撤销。
 */
@Service
public class RefreshTokenServiceImpl implements RefreshTokenService {

    private static final int RAW_TOKEN_BYTES = 32;

    private final AuthService authService;
    private final AppUserMapper appUserMapper;
    private final AuthRefreshFamilyMapper refreshFamilyMapper;
    private final AuthRefreshTokenMapper refreshTokenMapper;
    private final JwtTokenIssuer jwtTokenIssuer;
    private final RefreshTokenProperties properties;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();

    public RefreshTokenServiceImpl(
            AuthService authService,
            AppUserMapper appUserMapper,
            AuthRefreshFamilyMapper refreshFamilyMapper,
            AuthRefreshTokenMapper refreshTokenMapper,
            JwtTokenIssuer jwtTokenIssuer,
            RefreshTokenProperties properties,
            PlatformTransactionManager transactionManager,
            Clock clock
    ) {
        this.authService = authService;
        this.appUserMapper = appUserMapper;
        this.refreshFamilyMapper = refreshFamilyMapper;
        this.refreshTokenMapper = refreshTokenMapper;
        this.jwtTokenIssuer = jwtTokenIssuer;
        this.properties = properties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.clock = clock;
    }

    @Override
    public IssuedRefreshSession loginWithRefresh(String email, String rawPassword) {
        // 密码哈希核验在事务外执行，避免慢速 BCrypt 占用数据库锁
        AppUser verified = authService.verifyCredentials(email, rawPassword);

        return transactionTemplate.execute(status -> {
            AppUser current = appUserMapper.selectByIdForShare(verified.getId());
            if (current == null || current.getStatus() != AppUserStatus.ENABLED) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "当前账号不可用");
            }
            if (current.getAuthVersion() != verified.getAuthVersion()) {
                throw new BusinessException(ErrorCode.UNAUTHORIZED, "账号状态已变化，请重新登录");
            }

            Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
            Instant expiresAt = now.plus(properties.ttl());
            String rawRefreshToken = generateRawToken();
            byte[] tokenHash = sha256(rawRefreshToken);

            AuthRefreshFamily family = new AuthRefreshFamily();
            family.setUserId(current.getId());
            family.setAuthVersion(current.getAuthVersion());
            family.setExpiresAt(LocalDateTime.ofInstant(expiresAt, ZoneOffset.UTC));
            family.setCurrentTokenHash(tokenHash);
            int insertedFamily = refreshFamilyMapper.insert(family);
            if (insertedFamily != 1 || family.getFamilyId() == null) {
                throw new IllegalStateException("创建刷新令牌家族失败");
            }

            int insertedToken = refreshTokenMapper.insert(new AuthRefreshToken(tokenHash, family.getFamilyId()));
            if (insertedToken != 1) {
                throw new IllegalStateException("写入刷新令牌哈希失败");
            }

            LoginResponse loginResponse = issueLoginResponse(current);
            return new IssuedRefreshSession(loginResponse, rawRefreshToken, Duration.between(now, expiresAt));
        });
    }

    @Override
    public RefreshOutcome refresh(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            return RefreshOutcome.invalid();
        }

        byte[] presentedHash = sha256(rawRefreshToken);
        Long familyId = refreshTokenMapper.selectFamilyIdByTokenHash(presentedHash);
        if (familyId == null) {
            return RefreshOutcome.invalid();
        }

        Long userId = refreshFamilyMapper.selectUserIdByFamilyId(familyId);
        if (userId == null) {
            return RefreshOutcome.invalid();
        }

        return transactionTemplate.execute(status -> {
            // 固定锁顺序：先 app_user FOR SHARE，再 auth_refresh_family FOR UPDATE
            AppUser user = appUserMapper.selectByIdForShare(userId);
            AuthRefreshFamily family = refreshFamilyMapper.selectByIdForUpdate(familyId);
            if (family == null || !userId.equals(family.getUserId())) {
                return RefreshOutcome.invalid();
            }
            if (family.getRevokedAt() != null) {
                return RefreshOutcome.invalid();
            }

            Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
            LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
            if (family.getExpiresAt() == null || !family.getExpiresAt().isAfter(nowUtc)) {
                return RefreshOutcome.invalid();
            }

            if (user == null
                    || user.getStatus() != AppUserStatus.ENABLED
                    || user.getAuthVersion() != family.getAuthVersion()) {
                return RefreshOutcome.invalid();
            }

            // 命中家族历史哈希说明旧令牌被复用：先提交整条家族撤销，再由控制器返回 401
            if (!MessageDigest.isEqual(family.getCurrentTokenHash(), presentedHash)) {
                refreshFamilyMapper.revokeFamily(familyId, nowUtc);
                return RefreshOutcome.reused();
            }

            String nextRawToken = generateRawToken();
            byte[] nextHash = sha256(nextRawToken);
            int insertedToken = refreshTokenMapper.insert(new AuthRefreshToken(nextHash, familyId));
            int updatedFamily = refreshFamilyMapper.updateCurrentTokenHash(familyId, nextHash);
            if (insertedToken != 1 || updatedFamily != 1) {
                throw new IllegalStateException("轮换刷新令牌失败");
            }

            LoginResponse loginResponse = issueLoginResponse(user);
            Instant familyExpiresAt = family.getExpiresAt().toInstant(ZoneOffset.UTC);
            return RefreshOutcome.rotated(new IssuedRefreshSession(
                    loginResponse,
                    nextRawToken,
                    Duration.between(now, familyExpiresAt)
            ));
        });
    }

    @Override
    public void revokeByToken(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            return;
        }

        byte[] presentedHash = sha256(rawRefreshToken);
        Long familyId = refreshTokenMapper.selectFamilyIdByTokenHash(presentedHash);
        if (familyId == null) {
            return;
        }

        transactionTemplate.executeWithoutResult(status -> {
            AuthRefreshFamily family = refreshFamilyMapper.selectByIdForUpdate(familyId);
            if (family != null && family.getRevokedAt() == null) {
                LocalDateTime nowUtc = LocalDateTime.ofInstant(
                        clock.instant().truncatedTo(ChronoUnit.MILLIS),
                        ZoneOffset.UTC
                );
                refreshFamilyMapper.revokeFamily(familyId, nowUtc);
            }
        });
    }

    private LoginResponse issueLoginResponse(AppUser user) {
        Jwt jwt = jwtTokenIssuer.issueAccessToken(
                user.getId(),
                user.getSystemRole(),
                user.getAuthVersion()
        );
        return new LoginResponse(
                jwt.getTokenValue(),
                "Bearer",
                jwt.getExpiresAt(),
                user.getId(),
                user.getDisplayName()
        );
    }

    private String generateRawToken() {
        byte[] bytes = new byte[RAW_TOKEN_BYTES];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("当前 JVM 缺少 SHA-256 算法", exception);
        }
    }
}
