package com.localhub.auth.config;

import com.localhub.user.mapper.AppUserMapper;
import com.localhub.auth.service.TokenRevocationService;
import java.util.UUID;
import com.localhub.auth.controller.AuthController;
import com.localhub.activity.controller.AdminActivityController;
import com.localhub.activity.service.ActivityService;
import com.localhub.agentaction.controller.AgentActionController;
import com.localhub.agentaction.domain.AgentActionStatus;
import com.localhub.agentaction.domain.AgentActionType;
import com.localhub.agentaction.dto.AgentActionResponse;
import com.localhub.agentaction.service.AgentActionService;
import com.localhub.auth.dto.LoginResponse;
import com.localhub.auth.service.AuthService;
import com.localhub.auth.service.RefreshTokenService;
import com.localhub.category.controller.ActivityCategoryController;
import com.localhub.category.dto.ActivityCategoryResponse;
import com.localhub.category.service.ActivityCategoryService;
import com.localhub.common.response.PageResponse;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.reservation.controller.ReservationController;
import com.localhub.reservation.dto.ReservationQuery;
import com.localhub.reservation.dto.ReservationListItemResponse;
import com.localhub.reservation.dto.ReservationDetailResponse;
import com.localhub.reservation.dto.CreateReservationRequest;
import com.localhub.reservation.dto.ReservationResponse;
import com.localhub.reservation.domain.ReservationStatus;
import com.localhub.reservation.service.ReservationService;
import com.localhub.waitlist.controller.WaitlistController;
import com.localhub.waitlist.service.WaitlistService;
import com.localhub.notification.controller.NotificationController;
import com.localhub.notification.service.NotificationService;
import com.localhub.user.domain.SystemRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.authority.FactorGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 使用真实过滤链和签名令牌验证HTTP安全边界，不连接数据库
 *
 * <p>启用独立test环境以避开本机私有配置，失败时也不打印请求响应中的令牌
 * 个人接口使用已验证JWT中的身份，管理路径统一要求ADMIN，完整管理路径清单见ManagementAuthorizationTest
 */
@ActiveProfiles("test")
@WebMvcTest({AuthController.class, ActivityCategoryController.class, ReservationController.class,
        WaitlistController.class, NotificationController.class, AdminActivityController.class,
        AgentActionController.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import({SecurityConfiguration.class, JwtConfiguration.class, RefreshTokenCookieSupport.class,
        SecurityConfigurationTest.FixedClockConfiguration.class})
class SecurityConfigurationTest {
    @MockitoBean
    private AppUserMapper accountVersions;

    @MockitoBean
    private TokenRevocationService tokenRevocationService;

    private static final Instant NOW = Instant.parse("2026-10-28T02:00:00Z");
    private static final String TEST_SECRET = newSecret();
    private static final String PRIVATE_PATH = "/api/reservations";
    private static final String ACTION_ID = "2324d2db-42bf-489f-8548-b907cb8066d8";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Autowired
    private JwtAuthenticationConverter jwtAuthenticationConverter;

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private RefreshTokenService refreshTokenService;

    @MockitoBean
    private ActivityCategoryService activityCategoryService;

    @MockitoBean
    private ReservationService reservationService;

    @MockitoBean
    private WaitlistService waitlistService;

    @MockitoBean
    private NotificationService notificationService;

    @MockitoBean
    private ActivityService activityService;

    @MockitoBean
    private AgentActionService agentActionService;

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64", () -> TEST_SECRET);
    }

    @Test
    void publicRead_shouldAllowAnonymousWithoutCreatingSession() throws Exception {
        when(activityCategoryService.listEnabledCategories())
                .thenReturn(List.of(new ActivityCategoryResponse(1L, "音乐", null, 1)));

        mockMvc.perform(get("/api/categories"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data[0].name").value("音乐"))
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(result -> assertNull(result.getRequest().getSession(false)));

        verify(activityCategoryService).listEnabledCategories();
    }

    @Test
    void jsonLogin_shouldRemainPublicWithoutCsrfTokenOrSession() throws Exception {
        when(authService.login("security-test@example.com", "ExamplePassword123"))
                .thenReturn(new LoginResponse(token(), "Bearer", NOW.plusSeconds(900), 7L, "测试用户"));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"security-test@example.com","password":"ExamplePassword123"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tokenType").value("Bearer"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(result -> assertNull(result.getRequest().getSession(false)));

        verify(authService).login("security-test@example.com", "ExamplePassword123");
    }

    @Test
    void privateRequest_shouldRejectForgedUserIdWithoutBearerToken() throws Exception {
        assertUnauthorized(mockMvc.perform(get(PRIVATE_PATH)
                .header("X-User-Id", "999").param("userId", "888")))
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(result -> assertNull(result.getRequest().getSession(false)));

        verifyNoInteractions(reservationService);
    }

    @Test
    void privateRequest_shouldUseJwtIdentityAndIgnoreClientSuppliedUserId() throws Exception {
        when(reservationService.listReservations(eq(7L), any(ReservationQuery.class)))
                .thenReturn(PageResponse.of(0, 1, 10, List.of()));

        mockMvc.perform(get(PRIVATE_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                        .header("X-User-Id", "999").param("userId", "888"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.pageNum").value(1))
                .andExpect(jsonPath("$.data.pageSize").value(10))
                .andExpect(jsonPath("$.data.records").isArray())
                .andExpect(jsonPath("$.data.records").isEmpty())
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(result -> assertNull(result.getRequest().getSession(false)));

        verify(reservationService).listReservations(7L, new ReservationQuery(null, 1, 10));
        verifyNoMoreInteractions(reservationService);
    }

    @Test
    void privateRead_shouldBindFiltersAndSerializeFieldsWithJwtPrincipal() throws Exception {
        var query = new ReservationQuery(ReservationStatus.CONFIRMED, 2, 1);
        var now = LocalDateTime.of(2026, 9, 22, 12, 0);
        when(reservationService.listReservations(7L, query))
                .thenReturn(PageResponse.of(2, 2, 1, List.of(
                        new ReservationListItemResponse(500L, 100L, 20L, "城市音乐会",
                                "文化中心", now, now.plusHours(2),
                                ReservationStatus.CONFIRMED, now.minusDays(1), null))));

        mockMvc.perform(get(PRIVATE_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                        .param("status", "CONFIRMED").param("pageNum", "2").param("pageSize", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalPages").value(2))
                .andExpect(jsonPath("$.data.records[0].id").value(500))
                .andExpect(jsonPath("$.data.records[0].activityTitle").value("城市音乐会"))
                .andExpect(jsonPath("$.data.records[0].venueName").value("文化中心"))
                .andExpect(jsonPath("$.data.records[0].status").value("CONFIRMED"))
                .andExpect(jsonPath("$.data.records[0].startTime").value("2026-09-22T12:00:00"));

        verify(reservationService).listReservations(7L, query);
    }

    @ParameterizedTest
    @CsvSource({"pageNum,0", "pageNum,-1", "pageNum,abc", "status,UNKNOWN"})
    void privateRead_shouldRejectOtherInvalidFiltersAfterAuthentication(String parameter, String value) throws Exception {
        mockMvc.perform(get(PRIVATE_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                        .param(parameter, value))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(reservationService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "not-a-number", "9223372036854775808"})
    void invalidSubject_shouldBeRejectedBeforeControllerEvenWithValidSignature(String subject) throws Exception {
        String signedToken = sign(jwtEncoder, claims().subject(subject));

        assertUnauthorized(mockMvc.perform(get(PRIVATE_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedToken)));

        verifyNoInteractions(reservationService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "101"})
    void privateRead_shouldKeepPaginationValidationAfterAuthentication(String pageSize) throws Exception {
        mockMvc.perform(get(PRIVATE_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                        .param("pageSize", pageSize))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(reservationService);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"expired", "tampered", "wrong-key", "malformed"})
    void invalidBearer_shouldReturnUnifiedUnauthorizedBeforeController(String scenario) throws Exception {
        String invalidToken = switch (scenario) {
            case "expired" -> sign(jwtEncoder, claims().expiresAt(NOW.minusSeconds(1)));
            case "tampered" -> changedSubject(token());
            case "wrong-key" -> sign(new JwtConfiguration().jwtEncoder(newSecret()), claims());
            case "malformed" -> "not-a-jwt";
            default -> throw new IllegalArgumentException("未知测试场景");
        };

        assertUnauthorized(mockMvc.perform(get(PRIVATE_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + invalidToken)));

        verifyNoInteractions(reservationService);
    }

    @Test
    void migration_createShouldUseJwtIdentityAndRejectClientOverride() throws Exception {
        when(reservationService.createReservation(7L, new CreateReservationRequest(100L), "0"))
                .thenReturn(new ReservationResponse(1001L, 100L, ReservationStatus.CONFIRMED,
                        LocalDateTime.of(2026, 10, 28, 10, 0), null));
        mockMvc.perform(post(PRIVATE_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                        .header("X-User-Id", "999").param("userId", "888")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":100,\"userId\":999}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(1001));

        verify(reservationService).createReservation(7L, new CreateReservationRequest(100L), "0");
    }

    @Test
    void defaultLogout_shouldNotPretendToRevokeJwtOrRedirect() throws Exception {
        mockMvc.perform(post("/logout").header(HttpHeaders.AUTHORIZATION, "Bearer " + token()))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    void basicCredentials_shouldNotBecomeAnotherAuthenticationPath() throws Exception {
        String basic = Base64.getEncoder().encodeToString(
                "test-user:test-password".getBytes(StandardCharsets.UTF_8));

        assertUnauthorized(mockMvc.perform(get(PRIVATE_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Basic " + basic)));

        verifyNoInteractions(authService, reservationService);
    }

    @Test
    void publicRead_shouldNotBypassBearerValidationWhenInvalidTokenIsSupplied() throws Exception {
        assertUnauthorized(mockMvc.perform(get("/api/categories")
                .header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt")));

        verifyNoInteractions(activityCategoryService);
    }

    @Test
    void anonymousWrite_shouldNotMatchPublicGetRule() throws Exception {
        assertUnauthorized(mockMvc.perform(post("/api/categories")
                .contentType(MediaType.APPLICATION_JSON).content("{}")));

        verifyNoInteractions(activityCategoryService);
    }

    @Test
    void defaultLoginPage_shouldNotReplaceJsonAuthentication() throws Exception {
        assertUnauthorized(mockMvc.perform(get("/login")))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION));
    }

    @ParameterizedTest
    @EnumSource(ReservationStatus.class)
    void detail_shouldBindJwtIdentityAndSerializePublicFields(ReservationStatus orderStatus) throws Exception {
        when(reservationService.getReservationDetail(7L, 1001L)).thenReturn(detailResponse(orderStatus));

        var result = mockMvc.perform(get("/api/reservations/{reservationId}", 1001)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                        .header("X-User-Id", "999").param("userId", "888"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(1001))
                .andExpect(jsonPath("$.data.sessionId").value(100))
                .andExpect(jsonPath("$.data.activityId").value(20))
                .andExpect(jsonPath("$.data.activityTitle").value("周末城市摄影"))
                .andExpect(jsonPath("$.data.venueName").value("城市文化中心"))
                .andExpect(jsonPath("$.data.city").value("测试城市"))
                .andExpect(jsonPath("$.data.district").value("中心区"))
                .andExpect(jsonPath("$.data.address").value("测试路100号"))
                .andExpect(jsonPath("$.data.locationDetail").value("二层203活动室"))
                .andExpect(jsonPath("$.data.startTime").value("2026-10-24T12:00:00"))
                .andExpect(jsonPath("$.data.endTime").value("2026-10-24T14:00:00"))
                .andExpect(jsonPath("$.data.status").value(orderStatus.name()))
                .andExpect(jsonPath("$.data.reservedAt").value("2026-10-23T12:00:00"))
                .andExpect(jsonPath("$.data.userId").doesNotExist())
                .andExpect(jsonPath("$.data.creatorId").doesNotExist())
                .andExpect(jsonPath("$.data.activeMarker").doesNotExist())
                .andExpect(jsonPath("$.data.createdAt").doesNotExist())
                .andExpect(jsonPath("$.data.updatedAt").doesNotExist());
        if (orderStatus == ReservationStatus.CANCELLED) {
            result.andExpect(jsonPath("$.data.cancelledAt").value("2026-10-23T13:00:00"));
        } else {
            result.andExpect(jsonPath("$.data.cancelledAt").isEmpty());
        }
        verify(reservationService).getReservationDetail(7L, 1001L);
        verifyNoMoreInteractions(reservationService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc", "9223372036854775808"})
    void detail_shouldIgnoreMalformedLegacyUserHeader(String legacyUserId) throws Exception {
        when(reservationService.getReservationDetail(7L, 1001L))
                .thenReturn(detailResponse(ReservationStatus.CONFIRMED));

        mockMvc.perform(get("/api/reservations/1001")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                        .header("X-User-Id", legacyUserId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(1001));

        verify(reservationService).getReservationDetail(7L, 1001L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc", "9223372036854775808"})
    void detail_shouldRejectInvalidOrderIdBeforeService(String reservationId) throws Exception {
        mockMvc.perform(get("/api/reservations/{reservationId}", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(reservationService);
    }

    @Test
    void detail_shouldRequireBearerInsteadOfClientUserId() throws Exception {
        assertUnauthorized(mockMvc.perform(get("/api/reservations/1001")
                .header("X-User-Id", "7").param("userId", "7")));

        verifyNoInteractions(reservationService);
    }

    @Test
    void detail_shouldRejectExpiredTokenBeforeController() throws Exception {
        String expired = sign(jwtEncoder, claims().expiresAt(NOW.minusSeconds(1)));

        assertUnauthorized(mockMvc.perform(get("/api/reservations/1001")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + expired)));

        verifyNoInteractions(reservationService);
    }

    @Test
    void detail_shouldReturnUnifiedNotFoundResponse() throws Exception {
        when(reservationService.getReservationDetail(7L, 1001L))
                .thenThrow(new BusinessException(ErrorCode.NOT_FOUND, "预约订单不存在"));

        mockMvc.perform(get("/api/reservations/1001")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("预约订单不存在"))
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void migration_cancelShouldUseJwtIdentityWithoutRequestBody() throws Exception {
        var now = LocalDateTime.of(2026, 10, 28, 10, 0);
        when(reservationService.cancelReservation(7L, 1001L, "0"))
                .thenReturn(new ReservationResponse(1001L, 100L, ReservationStatus.CANCELLED,
                        now.minusHours(1), now));
        mockMvc.perform(post("/api/reservations/1001/cancel")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                        .header("X-User-Id", "999").param("userId", "888"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("CANCELLED"));

        verify(reservationService).cancelReservation(7L, 1001L, "0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/reservations", "/api/reservations/1001/cancel",
            "/api/waitlists", "/api/waitlists/2002/cancel"})
    void guardedWritesDeferOnlyAccountLookup(String path) throws Exception {
        mockMvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":100}"))
                .andExpect(status().isOk());
        verify(tokenRevocationService).isRevoked(anyString());
        verifyNoInteractions(accountVersions);
    }

    @Test
    void agentActionConfirmUsesTransactionalDecoder() throws Exception {
        String token = sign(jwtEncoder, claims().claim("auth_version", "19"));
        when(agentActionService.confirm(7L, ACTION_ID, "19"))
                .thenReturn(new AgentActionResponse(
                        ACTION_ID, AgentActionType.RESERVE, 100L, null,
                        AgentActionStatus.SUCCEEDED, null, null, null, null, null, null));

        mockMvc.perform(post("/api/agent-actions/{actionId}/confirm", ACTION_ID)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk());

        verify(tokenRevocationService).isRevoked(anyString());
        verifyNoInteractions(accountVersions);
        verify(agentActionService).confirm(7L, ACTION_ID, "19");
    }

    @ParameterizedTest
    @CsvSource({"GET,/api/reservations", "POST,/api/hot-sessions/1/commands",
            "POST,/api/notifications/1/read", "POST,/api/admin/activities",
            "POST,/api/agent-actions", "GET,/api/agent-actions/2324d2db-42bf-489f-8548-b907cb8066d8",
            "POST,/api/agent-actions/2324d2db-42bf-489f-8548-b907cb8066d8/reject"})
    void otherEndpointsKeepAccountCheckAtEntry(String method, String path) throws Exception {
        when(accountVersions.selectEnabledAuthVersion(7L)).thenReturn(1L);
        assertUnauthorized(mockMvc.perform(request(HttpMethod.valueOf(method), path)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token())));
        verify(accountVersions).selectEnabledAuthVersion(7L);
        verifyNoInteractions(agentActionService);
    }

    @ParameterizedTest
    @CsvSource({"GET,/api/agent-actions", "POST,/api/agent-actions/2324d2db-42bf-489f-8548-b907cb8066d8",
            "GET,/api/agent-actions/2324d2db-42bf-489f-8548-b907cb8066d8/reject",
            "GET,/api/agent-actions/2324d2db-42bf-489f-8548-b907cb8066d8/confirm",
            "POST,/api/agent-actions/2324d2db-42bf-489f-8548-b907cb8066d8/reject/extra"})
    void agentActions_shouldDenyUnlistedMethodsAndPaths(String method, String path) throws Exception {
        when(accountVersions.selectEnabledAuthVersion(7L)).thenReturn(0L);

        mockMvc.perform(request(HttpMethod.valueOf(method), path)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));

        verifyNoInteractions(agentActionService);
    }

    @ParameterizedTest
    @CsvSource({"GET,/api/waitlists", "GET,/api/notifications", "GET,/api/notifications/unread-count",
            "POST,/api/reservations", "POST,/api/reservations/1001/cancel", "POST,/api/waitlists",
            "POST,/api/waitlists/2002/cancel", "POST,/api/notifications/3003/read"})
    void migration_shouldRequireBearerOnEveryNewPrivateRoute(String method, String path) throws Exception {
        assertUnauthorized(mockMvc.perform(request(HttpMethod.valueOf(method), path)
                .header("X-User-Id", "7").param("userId", "7")
                .contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":100}")));
        verifyNoInteractions(reservationService, waitlistService, notificationService, activityService);
    }

    @ParameterizedTest
    @CsvSource({"GET,/api/waitlists", "GET,/api/notifications", "GET,/api/notifications/unread-count",
            "POST,/api/reservations", "POST,/api/reservations/1001/cancel", "POST,/api/waitlists",
            "POST,/api/waitlists/2002/cancel", "POST,/api/notifications/3003/read"})
    void migration_shouldRejectExpiredBearerOnEveryNewPrivateRoute(String method, String path) throws Exception {
        String expired = sign(jwtEncoder, claims().expiresAt(NOW.minusSeconds(1)));
        assertUnauthorized(mockMvc.perform(request(HttpMethod.valueOf(method), path)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + expired)
                .contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":100}")));
        verifyNoInteractions(reservationService, waitlistService, notificationService, activityService);
    }

    @ParameterizedTest
    @CsvSource({"POST,/api/reservations/1001", "POST,/api/waitlists/2002", "POST,/api/notifications",
            "POST,/api/notifications/3003", "GET,/api/notifications/3003",
            "POST,/api/reservations/1001/cancel/extra", "POST,/api/waitlists/2002/cancel/extra",
            "POST,/api/notifications/3003/read/extra"})
    void migration_shouldNotAuthorizeUnlistedNeighboringRoutes(String method, String path) throws Exception {
        mockMvc.perform(request(HttpMethod.valueOf(method), path)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(reservationService, waitlistService, notificationService, activityService);
    }

    @Test
    void adminRole_shouldRejectLegacyTokenEvenWithClaimedCreator() throws Exception {
        mockMvc.perform(post("/api/admin/activities")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token())
                        .header("X-User-Id", "1").param("creatorId", "1")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"categoryId":1,"venueId":2,"title":"测试活动","summary":"简介","description":"详情"}
                                """))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(activityService);
    }

    @ParameterizedTest
    @EnumSource(SystemRole.class)
    void adminRole_shouldConvertApplicationRoleAndPreserveJwtPrincipal(SystemRole role) {
        var jwt = jwtEncoder.encode(JwtEncoderParameters.from(claims().claim("roles", List.of(role.name())).build()));

        var authentication = jwtAuthenticationConverter.convert(jwt);

        assertNotNull(authentication);
        // 7.1使用Jwt的子类包装主体，检查内容相同，不要求Java对象引用相同
        Jwt principal = assertInstanceOf(Jwt.class, authentication.getPrincipal());
        assertEquals(jwt.getClaims(), principal.getClaims());
        assertTrue(jwt.getTokenValue().equals(principal.getTokenValue()));
        assertEquals("7", authentication.getName());
        // 框架还会附加Bearer认证因子，它不是ADMIN角色
        assertEquals(Set.of("ROLE_" + role.name(), FactorGrantedAuthority.BEARER_AUTHORITY),
                authentication.getAuthorities().stream().map(authority -> authority.getAuthority())
                        .collect(Collectors.toSet()));
    }

    @Test
    void adminRole_shouldNotReadAdminFromScopeInsteadOfRoles() {
        var jwt = jwtEncoder.encode(JwtEncoderParameters.from(
                claims().claim("scope", "ADMIN").claim("scp", List.of("ADMIN")).build()));

        var authentication = jwtAuthenticationConverter.convert(jwt);

        assertNotNull(authentication);
        assertTrue(authentication.isAuthenticated());
        assertEquals(Set.of(FactorGrantedAuthority.BEARER_AUTHORITY),
                authentication.getAuthorities().stream().map(authority -> authority.getAuthority())
                        .collect(Collectors.toSet()));
    }

    @ParameterizedTest
    @EnumSource(SystemRole.class)
    void adminRole_shouldKeepPersonalReadAvailableForBothRoles(SystemRole role) throws Exception {
        when(reservationService.listReservations(7L, new ReservationQuery(null, 1, 10)))
                .thenReturn(PageResponse.of(0, 1, 10, List.of()));
        String token = sign(jwtEncoder, claims().claim("roles", List.of(role.name())));

        mockMvc.perform(get("/api/reservations").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk());

        verify(reservationService).listReservations(7L, new ReservationQuery(null, 1, 10));
    }

    @Test
    void detail_shouldNotOpenDeeperGetPath() throws Exception {
        mockMvc.perform(get("/api/reservations/1001/cancel")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));

        verifyNoInteractions(reservationService);
    }

    private ReservationDetailResponse detailResponse(ReservationStatus orderStatus) {
        var reservedAt = LocalDateTime.of(2026, 10, 23, 12, 0);
        return new ReservationDetailResponse(
                1001L, 100L, 20L, "周末城市摄影", "城市文化中心",
                "测试城市", "中心区", "测试路100号", "二层203活动室",
                reservedAt.plusDays(1), reservedAt.plusDays(1).plusHours(2), orderStatus, reservedAt,
                orderStatus == ReservationStatus.CANCELLED ? reservedAt.plusHours(1) : null);
    }

    private ResultActions assertUnauthorized(ResultActions result) throws Exception {
        return result.andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("请先登录"))
                .andExpect(jsonPath("$.data").isEmpty());
    }

    private String token() {
        return sign(jwtEncoder, claims());
    }

    private JwtClaimsSet.Builder claims() {
        return JwtClaimsSet.builder().claim("auth_version", "0").issuer("localhub").subject("7")
                .id(UUID.randomUUID().toString())
                .audience(List.of("localhub-api"))
                .issuedAt(NOW.minusSeconds(60)).expiresAt(NOW.plusSeconds(900));
    }

    private String sign(JwtEncoder encoder, JwtClaimsSet.Builder claims) {
        return encoder.encode(JwtEncoderParameters.from(claims.build())).getTokenValue();
    }

    private String changedSubject(String token) {
        String[] parts = token.split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        assertTrue(payload.contains("\"sub\":\"7\""));
        String changed = Base64.getUrlEncoder().withoutPadding().encodeToString(
                payload.replace("\"sub\":\"7\"", "\"sub\":\"8\"").getBytes(StandardCharsets.UTF_8));
        return parts[0] + "." + changed + "." + parts[2];
    }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * 为当前Web切片补齐安全基础设施和固定时钟，不加载数据库配置
     */
    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebSecurity
    static class FixedClockConfiguration {
        @Bean
        Clock applicationClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}
