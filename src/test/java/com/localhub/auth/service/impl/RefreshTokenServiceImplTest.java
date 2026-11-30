package com.localhub.auth.service.impl;

import com.localhub.auth.config.RefreshTokenProperties;
import com.localhub.auth.domain.AuthRefreshFamily;
import com.localhub.auth.domain.AuthRefreshToken;
import com.localhub.auth.dto.IssuedRefreshSession;
import com.localhub.auth.dto.RefreshOutcome;
import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.auth.mapper.AuthRefreshFamilyMapper;
import com.localhub.auth.mapper.AuthRefreshTokenMapper;
import com.localhub.auth.service.AuthService;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.user.domain.AppUser;
import com.localhub.user.domain.AppUserStatus;
import com.localhub.user.domain.SystemRole;
import com.localhub.user.mapper.AppUserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RefreshTokenServiceImplTest {

    private static final Instant NOW = Instant.parse("2026-11-30T06:00:00Z");
    private static final Duration TTL = Duration.ofDays(14);

    @Mock
    private AuthService authService;

    @Mock
    private AppUserMapper appUserMapper;

    @Mock
    private AuthRefreshFamilyMapper refreshFamilyMapper;

    @Mock
    private AuthRefreshTokenMapper refreshTokenMapper;

    @Mock
    private JwtTokenIssuer jwtTokenIssuer;

    private StubTransactionManager transactionManager;
    private RefreshTokenServiceImpl service;

    @BeforeEach
    void setUp() {
        transactionManager = new StubTransactionManager();
        service = new RefreshTokenServiceImpl(
                authService,
                appUserMapper,
                refreshFamilyMapper,
                refreshTokenMapper,
                jwtTokenIssuer,
                new RefreshTokenProperties(TTL, true, List.of("http://127.0.0.1:8080")),
                transactionManager,
                Clock.fixed(NOW, ZoneOffset.UTC)
        );
    }

    @Test
    void loginWithRefresh_shouldVerifyOutsideTxStoreSha256HashAndIssueTokens() throws Exception {
        AppUser user = enabledUser(7L, 2L, SystemRole.USER);
        when(authService.verifyCredentials("u@example.com", "Secret!21")).thenReturn(user);
        when(appUserMapper.selectByIdForShare(7L)).thenReturn(user);
        when(refreshFamilyMapper.insert(any(AuthRefreshFamily.class))).thenAnswer(invocation -> {
            AuthRefreshFamily family = invocation.getArgument(0);
            family.setFamilyId(101L);
            return 1;
        });
        when(refreshTokenMapper.insert(any(AuthRefreshToken.class))).thenReturn(1);
        when(jwtTokenIssuer.issueAccessToken(7L, SystemRole.USER, 2L)).thenReturn(stubJwt());

        IssuedRefreshSession result = service.loginWithRefresh("u@example.com", "Secret!21");

        assertEquals(7L, result.loginResponse().userId());
        assertEquals("Bearer", result.loginResponse().tokenType());
        assertEquals("测试用户", result.loginResponse().displayName());
        assertEquals(TTL, result.remainingTtl());
        assertNotNull(result.refreshToken());
        assertFalse(result.refreshToken().isBlank());
        assertFalse(result.toString().contains(result.refreshToken()));
        assertEquals(1, transactionManager.commits);
        assertEquals(0, transactionManager.rollbacks);

        byte[] expectedHash = sha256(result.refreshToken());
        ArgumentCaptor<AuthRefreshFamily> familyCaptor = ArgumentCaptor.forClass(AuthRefreshFamily.class);
        verify(refreshFamilyMapper).insert(familyCaptor.capture());
        assertEquals(7L, familyCaptor.getValue().getUserId());
        assertEquals(2L, familyCaptor.getValue().getAuthVersion());
        assertEquals(LocalDateTime.ofInstant(NOW.plus(TTL), ZoneOffset.UTC), familyCaptor.getValue().getExpiresAt());
        assertArrayEquals(expectedHash, familyCaptor.getValue().getCurrentTokenHash());

        ArgumentCaptor<AuthRefreshToken> tokenCaptor = ArgumentCaptor.forClass(AuthRefreshToken.class);
        verify(refreshTokenMapper).insert(tokenCaptor.capture());
        assertEquals(101L, tokenCaptor.getValue().getFamilyId());
        assertArrayEquals(expectedHash, tokenCaptor.getValue().getTokenHash());
    }

    @Test
    void loginWithRefresh_shouldRejectWhenAuthVersionChangedAfterPasswordCheck() {
        AppUser verified = enabledUser(7L, 2L, SystemRole.USER);
        AppUser updated = enabledUser(7L, 3L, SystemRole.USER);
        when(authService.verifyCredentials("u@example.com", "Secret!21")).thenReturn(verified);
        when(appUserMapper.selectByIdForShare(7L)).thenReturn(updated);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> service.loginWithRefresh("u@example.com", "Secret!21")
        );

        assertEquals(ErrorCode.UNAUTHORIZED, exception.getErrorCode());
        assertEquals(0, transactionManager.commits);
        assertEquals(1, transactionManager.rollbacks);
        verifyNoInteractions(refreshFamilyMapper, refreshTokenMapper, jwtTokenIssuer);
    }

    @Test
    void refresh_shouldLockUserThenFamilyRotateHashAndPreserveExpiry() throws Exception {
        String currentRaw = "current-refresh-token";
        byte[] currentHash = sha256(currentRaw);
        AppUser user = enabledUser(7L, 2L, SystemRole.ADMIN);
        AuthRefreshFamily family = activeFamily(101L, 7L, 2L, NOW.plus(Duration.ofDays(5)), currentHash);

        when(refreshTokenMapper.selectFamilyIdByTokenHash(currentHash)).thenReturn(101L);
        when(refreshFamilyMapper.selectUserIdByFamilyId(101L)).thenReturn(7L);
        when(appUserMapper.selectByIdForShare(7L)).thenReturn(user);
        when(refreshFamilyMapper.selectByIdForUpdate(101L)).thenReturn(family);
        when(refreshTokenMapper.insert(any(AuthRefreshToken.class))).thenReturn(1);
        when(refreshFamilyMapper.updateCurrentTokenHash(eq(101L), any(byte[].class))).thenReturn(1);
        when(jwtTokenIssuer.issueAccessToken(7L, SystemRole.ADMIN, 2L)).thenReturn(stubJwt());

        RefreshOutcome outcome = service.refresh(currentRaw);

        assertEquals(RefreshOutcome.Status.ROTATED, outcome.status());
        assertNotNull(outcome.session());
        assertNotEquals(currentRaw, outcome.session().refreshToken());
        assertEquals(Duration.ofDays(5), outcome.session().remainingTtl());
        assertEquals(1, transactionManager.commits);

        InOrder order = inOrder(appUserMapper, refreshFamilyMapper);
        order.verify(appUserMapper).selectByIdForShare(7L);
        order.verify(refreshFamilyMapper).selectByIdForUpdate(101L);

        byte[] nextHash = sha256(outcome.session().refreshToken());
        assertFalse(Arrays.equals(currentHash, nextHash));
        verify(refreshFamilyMapper).updateCurrentTokenHash(101L, nextHash);
    }

    @Test
    void refresh_shouldCommitFamilyRevocationWhenHistoricalTokenIsReused() throws Exception {
        String oldRaw = "old-reused-token";
        byte[] oldHash = sha256(oldRaw);
        byte[] newerHash = sha256("newer-current-token");
        AppUser user = enabledUser(7L, 2L, SystemRole.USER);
        AuthRefreshFamily family = activeFamily(101L, 7L, 2L, NOW.plus(Duration.ofDays(5)), newerHash);

        when(refreshTokenMapper.selectFamilyIdByTokenHash(oldHash)).thenReturn(101L);
        when(refreshFamilyMapper.selectUserIdByFamilyId(101L)).thenReturn(7L);
        when(appUserMapper.selectByIdForShare(7L)).thenReturn(user);
        when(refreshFamilyMapper.selectByIdForUpdate(101L)).thenReturn(family);

        RefreshOutcome outcome = service.refresh(oldRaw);

        assertEquals(RefreshOutcome.Status.REUSED, outcome.status());
        assertNull(outcome.session());
        verify(refreshFamilyMapper).revokeFamily(101L, LocalDateTime.ofInstant(NOW, ZoneOffset.UTC));
        assertEquals(1, transactionManager.commits);
        assertEquals(0, transactionManager.rollbacks);
        verifyNoInteractions(jwtTokenIssuer);
    }

    @Test
    void refresh_shouldReturnInvalidOnBlankUnknownExpiredRevokedDisabledOrVersionMismatch() throws Exception {
        assertEquals(RefreshOutcome.Status.INVALID, service.refresh(null).status());
        assertEquals(RefreshOutcome.Status.INVALID, service.refresh("   ").status());

        String unknown = "unknown-token";
        when(refreshTokenMapper.selectFamilyIdByTokenHash(sha256(unknown))).thenReturn(null);
        assertEquals(RefreshOutcome.Status.INVALID, service.refresh(unknown).status());

        // 到期边界 expiresAt == now 视为已过期
        String expired = "expired-token";
        byte[] expiredHash = sha256(expired);
        when(refreshTokenMapper.selectFamilyIdByTokenHash(expiredHash)).thenReturn(201L);
        when(refreshFamilyMapper.selectUserIdByFamilyId(201L)).thenReturn(7L);
        when(appUserMapper.selectByIdForShare(7L)).thenReturn(enabledUser(7L, 0L, SystemRole.USER));
        when(refreshFamilyMapper.selectByIdForUpdate(201L))
                .thenReturn(activeFamily(201L, 7L, 0L, NOW, expiredHash));
        assertEquals(RefreshOutcome.Status.INVALID, service.refresh(expired).status());

        // 账号版本变化导致旧家族失效
        String staleVersion = "stale-version-token";
        byte[] staleHash = sha256(staleVersion);
        when(refreshTokenMapper.selectFamilyIdByTokenHash(staleHash)).thenReturn(202L);
        when(refreshFamilyMapper.selectUserIdByFamilyId(202L)).thenReturn(7L);
        when(appUserMapper.selectByIdForShare(7L)).thenReturn(enabledUser(7L, 4L, SystemRole.USER));
        when(refreshFamilyMapper.selectByIdForUpdate(202L))
                .thenReturn(activeFamily(202L, 7L, 3L, NOW.plus(Duration.ofDays(1)), staleHash));
        assertEquals(RefreshOutcome.Status.INVALID, service.refresh(staleVersion).status());

        // 账号禁用导致失效
        String disabledTok = "disabled-user-token";
        byte[] disabledHash = sha256(disabledTok);
        AppUser disabledUser = enabledUser(7L, 3L, SystemRole.USER);
        disabledUser.setStatus(AppUserStatus.DISABLED);
        when(refreshTokenMapper.selectFamilyIdByTokenHash(disabledHash)).thenReturn(203L);
        when(refreshFamilyMapper.selectUserIdByFamilyId(203L)).thenReturn(7L);
        when(appUserMapper.selectByIdForShare(7L)).thenReturn(disabledUser);
        when(refreshFamilyMapper.selectByIdForUpdate(203L))
                .thenReturn(activeFamily(203L, 7L, 3L, NOW.plus(Duration.ofDays(1)), disabledHash));
        assertEquals(RefreshOutcome.Status.INVALID, service.refresh(disabledTok).status());

        verify(refreshFamilyMapper, never()).revokeFamily(anyLong(), any());
        verifyNoInteractions(jwtTokenIssuer);
    }

    @Test
    void revokeByToken_shouldRevokeActiveFamilyIdempotently() throws Exception {
        service.revokeByToken(null);
        service.revokeByToken(" ");

        String raw = "logout-token";
        byte[] hash = sha256(raw);
        AuthRefreshFamily active = activeFamily(301L, 7L, 0L, NOW.plus(TTL), hash);
        when(refreshTokenMapper.selectFamilyIdByTokenHash(hash)).thenReturn(301L);
        when(refreshFamilyMapper.selectByIdForUpdate(301L)).thenReturn(active);

        service.revokeByToken(raw);
        verify(refreshFamilyMapper).revokeFamily(301L, LocalDateTime.ofInstant(NOW, ZoneOffset.UTC));

        // 已撤销时再次调用不再重复写入
        active.setRevokedAt(LocalDateTime.ofInstant(NOW, ZoneOffset.UTC));
        service.revokeByToken(raw);
        verify(refreshFamilyMapper, times(1)).revokeFamily(anyLong(), any());
    }

    private static AppUser enabledUser(long id, long authVersion, SystemRole role) {
        AppUser user = new AppUser();
        user.setId(id);
        user.setEmail("u@example.com");
        user.setDisplayName("测试用户");
        user.setAuthVersion(authVersion);
        user.setSystemRole(role);
        user.setStatus(AppUserStatus.ENABLED);
        return user;
    }

    private static AuthRefreshFamily activeFamily(
            long familyId,
            long userId,
            long authVersion,
            Instant expiresAt,
            byte[] currentHash
    ) {
        AuthRefreshFamily family = new AuthRefreshFamily();
        family.setFamilyId(familyId);
        family.setUserId(userId);
        family.setAuthVersion(authVersion);
        family.setExpiresAt(LocalDateTime.ofInstant(expiresAt, ZoneOffset.UTC));
        family.setCurrentTokenHash(currentHash);
        return family;
    }

    private static Jwt stubJwt() {
        return new Jwt(
                "header.payload.signature",
                NOW,
                NOW.plusSeconds(900),
                Map.of("alg", "HS256"),
                Map.of("sub", "7")
        );
    }

    private static byte[] sha256(String value) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    }

    private static final class StubTransactionManager implements PlatformTransactionManager {
        int commits;
        int rollbacks;

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
            commits++;
        }

        @Override
        public void rollback(TransactionStatus status) {
            rollbacks++;
        }
    }
}
