package com.localhub.auth.config;

import com.localhub.activity.controller.ActivityController;
import com.localhub.activity.controller.AdminActivityController;
import com.localhub.activity.service.ActivityService;
import com.localhub.activitysession.controller.AdminActivitySessionController;
import com.localhub.activitysession.service.ActivitySessionService;
import com.localhub.auth.support.JwtMvcTestSupport;
import com.localhub.category.controller.ActivityCategoryController;
import com.localhub.category.controller.AdminActivityCategoryController;
import com.localhub.category.service.ActivityCategoryService;
import com.localhub.common.response.PageResponse;
import com.localhub.reservation.controller.ReservationController;
import com.localhub.reservation.dto.ReservationQuery;
import com.localhub.reservation.service.ReservationService;
import com.localhub.user.controller.AdminUserController;
import com.localhub.user.service.AdminUserService;
import com.localhub.venue.controller.AdminVenueController;
import com.localhub.venue.controller.VenueController;
import com.localhub.venue.service.VenueService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 逐项验证当前22个管理接口的JWT访问边界，不连接数据库
 *
 * <p>使用真实签名、验签、角色转换和Controller，只替换Service
 * ADMIN用例检查准确的业务方法被调用，响应字段及业务错误由各模块MVC测试保留覆盖
 */
@WebMvcTest({AdminActivityCategoryController.class, AdminVenueController.class,
        AdminActivityController.class, AdminActivitySessionController.class,
        AdminUserController.class,
        ActivityCategoryController.class, VenueController.class, ActivityController.class,
        ReservationController.class})
class ManagementAuthorizationTest extends JwtMvcTestSupport {
    private static final String CATEGORY = "{\"name\":\"测试分类\",\"sortOrder\":1}";
    private static final String VENUE = """
            {"name":"测试场馆","city":"测试城市","address":"测试路1号","contactPhone":"010-12345678"}
            """;
    private static final String ACTIVITY = """
            {"categoryId":9,"venueId":8,"title":"测试活动","summary":"活动简介","description":"活动详情"}
            """;
    private static final String SESSION = """
            {"startTime":"2026-12-01T19:00:00","endTime":"2026-12-01T21:00:00",
             "bookingStartTime":"2026-10-01T09:00:00","bookingEndTime":"2026-11-30T18:00:00",
             "locationDetail":"二层A厅","capacity":100}
            """;

    @MockitoBean private ActivityCategoryService categoryService;
    @MockitoBean private VenueService venueService;
    @MockitoBean private ActivityService activityService;
    @MockitoBean private ActivitySessionService sessionService;
    @MockitoBean private AdminUserService adminUserService;
    @MockitoBean private ReservationService reservationService;

    @ParameterizedTest(name = "未登录 {0}")
    @MethodSource("managementRoutes")
    void management_shouldRequireBearerForEveryEndpoint(Route route) throws Exception {
        mockMvc.perform(buildRequest(route).header("X-User-Id", "10").header("X-Role", "ADMIN"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));
        verifyNoInteractions(categoryService, venueService, activityService, sessionService, adminUserService, reservationService);
    }

    @ParameterizedTest(name = "USER {0}")
    @MethodSource("managementRoutes")
    void management_shouldRejectOrdinaryUserForEveryEndpoint(Route route) throws Exception {
        mockMvc.perform(buildRequest(route)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(1L, List.of("USER")))
                        .header("X-User-Id", "10").header("X-Role", "ADMIN").param("role", "ADMIN"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(categoryService, venueService, activityService, sessionService, adminUserService, reservationService);
    }

    @ParameterizedTest(name = "ORGANIZER 允许 {0}")
    @MethodSource("organizerAllowedRoutes")
    void management_shouldRouteOrganizerToOwnerScopedMethods(Route route) throws Exception {
        mockMvc.perform(buildRequest(route)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(25L, List.of("ORGANIZER"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200));

        Object service = "activity".equals(route.service()) ? activityService : sessionService;
        var calls = mockingDetails(service).getInvocations().stream().toList();
        assertEquals(1, calls.size(), "主办方请求应进入预期的Service且只调用一次");
        assertEquals(route.serviceMethod(), calls.getFirst().getMethod().getName());
    }

    @ParameterizedTest(name = "ORGANIZER 拒绝 {0}")
    @MethodSource("adminOnlyRoutes")
    void management_shouldRejectOrganizerOnAdminOnlyEndpoints(Route route) throws Exception {
        mockMvc.perform(buildRequest(route)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(25L, List.of("ORGANIZER"))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(categoryService, venueService, activityService, sessionService, adminUserService, reservationService);
    }

    @ParameterizedTest(name = "ADMIN {0}")
    @MethodSource("managementRoutes")
    void management_shouldReachExpectedServiceForEveryEndpointAsAdmin(Route route) throws Exception {
        mockMvc.perform(buildRequest(route)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(10L, List.of("ADMIN"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(result -> assertNull(result.getRequest().getSession(false)));

        Object service = switch (route.service()) {
            case "category" -> categoryService;
            case "venue" -> venueService;
            case "activity" -> activityService;
            case "session" -> sessionService;
            case "user" -> adminUserService;
            default -> throw new IllegalArgumentException("测试路径的Service配置错误");
        };
        var calls = mockingDetails(service).getInvocations().stream().toList();
        assertEquals(1, calls.size(), "请求应进入预期的Service且只调用一次");
        assertEquals(route.serviceMethod(), calls.getFirst().getMethod().getName());
    }

    @ParameterizedTest
    @CsvSource({"GET,/api/admin/categories", "POST,/api/admin/venues", "PUT,/api/admin/categories/9",
            "PATCH,/api/admin/activities/10", "DELETE,/api/admin/venues/8"})
    void management_shouldNotGrantAdminToLegacyToken(String method, String path) throws Exception {
        mockMvc.perform(request(HttpMethod.valueOf(method), path)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(10L, null)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(categoryService, venueService, activityService, sessionService, adminUserService, reservationService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/categories", "/api/venues", "/api/activities", "/api/activities/10"})
    void management_shouldKeepPublicReadAnonymous(String path) throws Exception {
        mockMvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200));
    }

    @Test
    void management_shouldKeepPersonalReadAvailableToOrdinaryUser() throws Exception {
        var query = new ReservationQuery(null, 1, 10);
        when(reservationService.listReservations(1L, query)).thenReturn(PageResponse.of(0, 1, 10, List.of()));

        mockMvc.perform(authenticatedGet("/api/reservations"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.records").isEmpty());

        verify(reservationService).listReservations(1L, query);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/internal/unlisted", "/api/administration/categories", "/actuator/env"})
    void management_shouldStillDenyUnlistedNonAdminPaths(String path) throws Exception {
        mockMvc.perform(get(path)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + signedTokenForTest(10L, List.of("ADMIN"))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
    }

    private MockHttpServletRequestBuilder buildRequest(Route route) {
        var request = request(HttpMethod.valueOf(route.method()), route.path());
        if (route.body() != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(route.body());
        }
        return request;
    }

    static Stream<Route> adminOnlyRoutes() {
        return Stream.of(
                new Route("POST", "/api/admin/categories", CATEGORY, "category", "createCategory"),
                new Route("GET", "/api/admin/categories", null, "category", "listCategoriesForAdmin"),
                new Route("GET", "/api/admin/categories/9", null, "category", "getCategoryById"),
                new Route("PUT", "/api/admin/categories/9", CATEGORY, "category", "updateCategory"),
                new Route("DELETE", "/api/admin/categories/9", null, "category", "disableCategory"),
                new Route("POST", "/api/admin/venues", VENUE, "venue", "createVenue"),
                new Route("GET", "/api/admin/venues", null, "venue", "listVenuesForAdmin"),
                new Route("GET", "/api/admin/venues/8", null, "venue", "getVenueById"),
                new Route("PUT", "/api/admin/venues/8", VENUE, "venue", "updateVenue"),
                new Route("DELETE", "/api/admin/venues/8", null, "venue", "disableVenue"),
                new Route("GET", "/api/admin/users", null, "user", "listUsers"),
                new Route("PATCH", "/api/admin/users/2/role", "{\"role\":\"ORGANIZER\"}", "user", "updateUserRole")
        );
    }

    static Stream<Route> organizerAllowedRoutes() {
        return Stream.of(
                new Route("POST", "/api/admin/activities", ACTIVITY, "activity", "createDraft"),
                new Route("GET", "/api/admin/activities", null, "activity", "listActivitiesForAdmin"),
                new Route("GET", "/api/admin/activities/10", null, "activity", "getActivityForOwner"),
                new Route("PATCH", "/api/admin/activities/10", "{\"title\":\"修改后的活动\"}", "activity", "updateActivityForOwner"),
                new Route("DELETE", "/api/admin/activities/10", null, "activity", "deleteDraftForOwner"),
                new Route("POST", "/api/admin/activities/10/publish", null, "activity", "publishActivityForOwner"),
                new Route("POST", "/api/admin/activities/10/cancel", null, "activity", "cancelActivityForOwner"),
                new Route("POST", "/api/admin/activities/10/sessions", SESSION, "session", "createSessionForOwner"),
                new Route("GET", "/api/admin/activities/10/sessions", null, "session", "listSessionsForOwner"),
                new Route("PUT", "/api/admin/activities/10/sessions/100", SESSION, "session", "updateSessionForOwner"),
                new Route("DELETE", "/api/admin/activities/10/sessions/100", null, "session", "deleteDraftSessionForOwner"),
                new Route("POST", "/api/admin/activities/10/sessions/100/cancel", null, "session", "cancelSessionForOwner")
        );
    }

    /** 测试清单与当前五组管理Controller的实际方法逐一对应 */
    static Stream<Route> managementRoutes() {
        return Stream.concat(
                adminOnlyRoutes(),
                Stream.of(
                        new Route("POST", "/api/admin/activities", ACTIVITY, "activity", "createDraft"),
                        new Route("GET", "/api/admin/activities", null, "activity", "listActivitiesForAdmin"),
                        new Route("GET", "/api/admin/activities/10", null, "activity", "getActivityForAdmin"),
                        new Route("PATCH", "/api/admin/activities/10", "{\"title\":\"修改后的活动\"}", "activity", "updateActivity"),
                        new Route("DELETE", "/api/admin/activities/10", null, "activity", "deleteDraft"),
                        new Route("POST", "/api/admin/activities/10/publish", null, "activity", "publishActivity"),
                        new Route("POST", "/api/admin/activities/10/cancel", null, "activity", "cancelActivity"),
                        new Route("POST", "/api/admin/activities/10/sessions", SESSION, "session", "createSession"),
                        new Route("GET", "/api/admin/activities/10/sessions", null, "session", "listSessionsForAdmin"),
                        new Route("PUT", "/api/admin/activities/10/sessions/100", SESSION, "session", "updateSession"),
                        new Route("DELETE", "/api/admin/activities/10/sessions/100", null, "session", "deleteDraftSession"),
                        new Route("POST", "/api/admin/activities/10/sessions/100/cancel", null, "session", "cancelSession")
                )
        );
    }

    record Route(String method, String path, String body, String service, String serviceMethod) {
        @Override
        public String toString() {
            return method + " " + path;
        }
    }
}
