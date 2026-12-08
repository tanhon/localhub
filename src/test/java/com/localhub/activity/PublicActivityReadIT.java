package com.localhub.activity;

import com.localhub.activity.dto.PublicActivityQuery;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activity.service.ActivityService;
import com.localhub.category.dto.UpdateActivityCategoryRequest;
import com.localhub.category.service.ActivityCategoryService;
import com.localhub.venue.dto.UpdateVenueRequest;
import com.localhub.venue.service.VenueService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用真实 MySQL 验证分类和场馆的资料版本以及公开场次查询，测试数据随事务回滚。 */
@Tag("integration")
@ActiveProfiles("local")
@AutoConfigureMockMvc(addFilters = false, print = MockMvcPrint.NONE)
@Import(PublicActivityReadIT.FixedTimeConfiguration.class)
@SpringBootTest(properties = {
        "localhub.activity.detail-warmup.enabled=false",
        "localhub.hot-reservation.enabled=false",
        "localhub.messaging.rabbitmq.enabled=false",
        "localhub.outbox.processing.enabled=false",
        "localhub.outbox.publication.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.waitlist.maintenance.enabled=false"
})
@Transactional(isolation = Isolation.READ_COMMITTED)
class PublicActivityReadIT {

    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-11-03T10:00:00.123456Z"), ZoneOffset.UTC
    );
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK).truncatedTo(ChronoUnit.MILLIS);

    private static final String CATEGORY_UPDATED_AT = "SELECT updated_at FROM activity_category WHERE id = ?";
    private static final String VENUE_UPDATED_AT = "SELECT updated_at FROM venue WHERE id = ?";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private ActivityMapper activityMapper;
    @Autowired private ActivityService activities;
    @Autowired private ActivityCategoryService categories;
    @Autowired private VenueService venues;

    private String categoryName;
    private long categoryId;
    private long venueId;
    private long creatorId;

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        String encoded = Base64.getEncoder().encodeToString(key);
        registry.add("localhub.jwt.secret-base64", () -> encoded);
    }

    @BeforeEach
    void createFixtures() {
        String key = UUID.randomUUID().toString();
        creatorId = insert(
                "INSERT INTO app_user(email, password_hash, display_name) VALUES (?, 'fixture', ?)",
                "read+" + key + "@example.test", "read-" + key
        );
        categoryName = "资料验证-" + key;
        // 行时间领先数据库时钟，稳定覆盖同毫秒连续写入所需的版本推进分支。
        categoryId = insert("""
                INSERT INTO activity_category(name, icon_url, updated_at)
                VALUES (?, '/icons/original.svg', DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL 1 DAY))
                """, categoryName);
        venueId = insert("""
                INSERT INTO venue(name, city, district, address, description, contact_phone, updated_at)
                VALUES ('测试场馆', '杭州', '西湖区', '测试路1号', '原介绍', '10086',
                        DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL 1 DAY))
                """);
    }

    @Test
    void categoryEditsAndDisable_shouldClearIconAndAdvanceRevision() {
        long activityId = publishActivity("分类资料验证");
        Revision before = revision(CATEGORY_UPDATED_AT, categoryId, activityId);

        categories.updateCategory(categoryId, new UpdateActivityCategoryRequest(categoryName, null, 1));
        assertNull(jdbc.queryForObject(
                "SELECT icon_url FROM activity_category WHERE id = ?", String.class, categoryId
        ));
        Revision firstEdit = revision(CATEGORY_UPDATED_AT, categoryId, activityId);
        assertRevisionAdvanced(before, firstEdit);

        categories.updateCategory(categoryId, new UpdateActivityCategoryRequest(categoryName, null, 2));
        Revision secondEdit = revision(CATEGORY_UPDATED_AT, categoryId, activityId);
        assertRevisionAdvanced(firstEdit, secondEdit);

        categories.disableCategory(categoryId);
        Revision disabled = revision(CATEGORY_UPDATED_AT, categoryId, activityId);
        assertRevisionAdvanced(secondEdit, disabled);
        assertEquals("DISABLED", jdbc.queryForObject(
                "SELECT status FROM activity_category WHERE id = ?", String.class, categoryId
        ));

        categories.disableCategory(categoryId);
        assertEquals(disabled, revision(CATEGORY_UPDATED_AT, categoryId, activityId));
    }

    @Test
    void venueEditsAndDisable_shouldClearDescriptionAndAdvanceRevision_whenReferencedByPublishedActivity() {
        long activityId = publishActivity("场馆资料验证");
        Revision before = revision(VENUE_UPDATED_AT, venueId, activityId);

        venues.updateVenue(venueId, new UpdateVenueRequest(
                "测试场馆", "杭州", "西湖区", "测试路1号", null, "10086"
        ));
        assertNull(jdbc.queryForObject(
                "SELECT description FROM venue WHERE id = ?", String.class, venueId
        ));
        Revision firstEdit = revision(VENUE_UPDATED_AT, venueId, activityId);
        assertRevisionAdvanced(before, firstEdit);

        venues.updateVenue(venueId, new UpdateVenueRequest(
                "测试场馆", "杭州", "西湖区", "测试路1号", null, "10087"
        ));
        Revision secondEdit = revision(VENUE_UPDATED_AT, venueId, activityId);
        assertRevisionAdvanced(firstEdit, secondEdit);

        venues.disableVenue(venueId);
        Revision disabled = revision(VENUE_UPDATED_AT, venueId, activityId);
        assertRevisionAdvanced(secondEdit, disabled);
        assertEquals("DISABLED", jdbc.queryForObject(
                "SELECT status FROM venue WHERE id = ?", String.class, venueId
        ));

        venues.disableVenue(venueId);
        assertEquals(disabled, revision(VENUE_UPDATED_AT, venueId, activityId));
    }

    @Test
    void venueEdit_shouldClearDistrict_whenNoPublishedActivityReferencesVenue() {
        venues.updateVenue(venueId, new UpdateVenueRequest(
                "测试场馆", "杭州", null, "测试路1号", "原介绍", "10086"
        ));

        assertNull(jdbc.queryForObject("SELECT district FROM venue WHERE id = ?", String.class, venueId));
    }

    @Test
    void venueEdit_shouldReturnConflict_whenClearingDistrictOfPublishedActivityVenue() throws Exception {
        long activityId = publishActivity("场馆区县锁定验证");
        Revision before = revision(VENUE_UPDATED_AT, venueId, activityId);

        mvc.perform(put("/api/admin/venues/{id}", venueId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"测试场馆","city":"杭州","district":null,"address":"测试路1号",
                                 "description":"原介绍","contactPhone":"10086"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));

        assertEquals("西湖区", jdbc.queryForObject("SELECT district FROM venue WHERE id = ?", String.class, venueId));
        assertEquals(before, revision(VENUE_UPDATED_AT, venueId, activityId));
    }

    @Test
    void publicListAndDetail_shouldUseSameSessionCutoffs() throws Exception {
        long activityA = publishActivity("还有可见场次");
        long activityB = publishActivity("预约恰好截止");
        long activityC = publishActivity("场次恰好开始");
        LocalDateTime firstVisibleStart = NOW.plusHours(2);

        insertSession(activityA, NOW.plusHours(1), NOW.minus(1, ChronoUnit.MILLIS));
        insertSession(activityA, firstVisibleStart, NOW.plus(1, ChronoUnit.MILLIS));
        insertSession(activityA, NOW.plusHours(3), NOW.plusHours(1));
        insertSession(activityB, NOW.plusHours(1), NOW);
        insertSession(activityC, NOW, NOW);

        var page = activities.listPublishedActivities(new PublicActivityQuery(
                null, categoryId, null, null, null, null, 1, 12
        ));
        assertEquals(1L, page.total());
        assertEquals(1, page.records().size());
        assertEquals(activityA, page.records().getFirst().id());
        assertEquals(firstVisibleStart, page.records().getFirst().nextSessionStartTime());

        assertEquals(2, activities.getPublishedActivityDetail(activityA).sessions().size());
        mvc.perform(get("/api/activities/{id}", activityB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sessions").isArray())
                .andExpect(jsonPath("$.data.sessions").isEmpty());
        mvc.perform(get("/api/activities/{id}", activityC))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sessions").isArray())
                .andExpect(jsonPath("$.data.sessions").isEmpty());
    }

    @Test
    void publicListAndDetail_shouldExposeHotSessionFlagsSortingAndFilter() throws Exception {
        long earlierNormal = publishActivity("更早开场的普通活动");
        long laterHot = publishActivity("稍晚开场的热点活动");
        long pausedHot = publishActivity("暂停中的热点活动");

        insertSession(earlierNormal, NOW.plusHours(2), NOW.plusHours(1));
        long hotSessionId = insertSessionReturningId(laterHot, NOW.plusHours(5), NOW.plusHours(4));
        long pausedSessionId = insertSessionReturningId(pausedHot, NOW.plusHours(6), NOW.plusHours(5));

        jdbc.update("INSERT INTO hot_session_control(session_id, phase) VALUES (?, 'READY')", hotSessionId);
        jdbc.update("INSERT INTO hot_session_control(session_id, phase) VALUES (?, 'PAUSED')", pausedSessionId);

        // 默认 HOT_FIRST：热点活动排在更早开场的普通活动之前
        mvc.perform(get("/api/activities").param("categoryId", String.valueOf(categoryId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(3))
                .andExpect(jsonPath("$.data.records[0].id").value(laterHot))
                .andExpect(jsonPath("$.data.records[0].hasHotSession").value(true))
                .andExpect(jsonPath("$.data.records[1].id").value(pausedHot))
                .andExpect(jsonPath("$.data.records[1].hasHotSession").value(true))
                .andExpect(jsonPath("$.data.records[2].id").value(earlierNormal))
                .andExpect(jsonPath("$.data.records[2].hasHotSession").value(false));

        // sort=TIME：按开场时间纯升序
        mvc.perform(get("/api/activities")
                        .param("categoryId", String.valueOf(categoryId))
                        .param("sort", "TIME"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records[0].id").value(earlierNormal))
                .andExpect(jsonPath("$.data.records[1].id").value(laterHot));

        // hotOnly=true：仅返回存在活跃热点场次的活动
        mvc.perform(get("/api/activities")
                        .param("categoryId", String.valueOf(categoryId))
                        .param("hotOnly", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.records[0].id").value(laterHot))
                .andExpect(jsonPath("$.data.records[1].id").value(pausedHot));

        // 详情接口正确区分 hotMode 与 hotPaused
        mvc.perform(get("/api/activities/{id}", laterHot))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sessions[0].hotMode").value(true))
                .andExpect(jsonPath("$.data.sessions[0].hotPaused").value(false));

        mvc.perform(get("/api/activities/{id}", pausedHot))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sessions[0].hotMode").value(true))
                .andExpect(jsonPath("$.data.sessions[0].hotPaused").value(true));
    }

    private long insertSessionReturningId(long activityId, LocalDateTime start, LocalDateTime bookingEnd) {
        return insert("""
                INSERT INTO activity_session(activity_id, start_time, end_time, booking_start_time, booking_end_time,
                                             capacity, remaining_capacity)
                VALUES (?, ?, ?, ?, ?, 10, 10)
                """, activityId, start, start.plusHours(1), NOW.minusDays(1), bookingEnd);
    }

    private long publishActivity(String title) {
        return insert("""
                INSERT INTO activity(category_id, venue_id, creator_id, title, summary, description, status, published_at)
                VALUES (?, ?, ?, ?, '测试简介', '测试详情', 'PUBLISHED', ?)
                """, categoryId, venueId, creatorId, title, NOW.minusDays(1));
    }

    private void insertSession(long activityId, LocalDateTime start, LocalDateTime bookingEnd) {
        jdbc.update("""
                INSERT INTO activity_session(activity_id, start_time, end_time, booking_start_time, booking_end_time,
                                             capacity, remaining_capacity)
                VALUES (?, ?, ?, ?, ?, 10, 10)
                """, activityId, start, start.plusHours(1), NOW.minusDays(1), bookingEnd);
    }

    private Revision revision(String timestampSql, long catalogId, long activityId) {
        LocalDateTime updatedAt = jdbc.queryForObject(timestampSql, LocalDateTime.class, catalogId);
        String detailVersion = activityMapper.selectPublishedDetailVersionById(activityId);
        assertNotNull(detailVersion);
        return new Revision(updatedAt, detailVersion);
    }

    private static void assertRevisionAdvanced(Revision before, Revision after) {
        assertEquals(before.updatedAt().plus(1, ChronoUnit.MILLIS), after.updatedAt());
        assertNotEquals(before.detailVersion(), after.detailVersion());
    }

    private long insert(String sql, Object... args) {
        var keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            return statement;
        }, keys);
        return Objects.requireNonNull(keys.getKey()).longValue();
    }

    private record Revision(LocalDateTime updatedAt, String detailVersion) {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedTimeConfiguration {
        @Bean
        @Primary
        Clock publicActivityClock() {
            return CLOCK;
        }
    }
}
