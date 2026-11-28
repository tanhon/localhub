package com.localhub.waitlist.integration;

import com.localhub.waitlist.domain.WaitlistStatus;
import com.localhub.waitlist.dto.WaitlistQuery;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import com.localhub.waitlist.service.WaitlistMaintenanceService;
import com.localhub.waitlist.service.WaitlistService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.ActiveProfiles;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用真实MySQL验证截止提示、持久化状态和清理任务之间的边界
 *
 * <p>测试本身不开事务，查询前后对比数据快照，确认列表查询没有隐式写库
 */
@Tag("integration")
@ActiveProfiles("local")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "localhub.waitlist.maintenance.enabled=false",
                "localhub.waitlist.allocation.enabled=false",
                "localhub.outbox.processing.enabled=false"
        }
)
class WaitlistStatusHintIT {
    private final JdbcTemplate jdbcTemplate;
    private final WaitlistService waitlistService;
    private final WaitlistEntryMapper waitlistMapper;
    private final WaitlistMaintenanceService maintenanceService;
    private final Clock clock;

    // 只清理本测试创建并记录了ID的数据，不依赖现有用户或业务场次
    private Long userId;
    private Long otherUserId;
    private Long categoryId;
    private Long venueId;
    private Long activityId;
    private Long sessionId;
    private LocalDateTime now;

    @Autowired
    WaitlistStatusHintIT(JdbcTemplate jdbcTemplate, WaitlistService waitlistService,
                         WaitlistEntryMapper waitlistMapper,
                         WaitlistMaintenanceService maintenanceService, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.waitlistService = waitlistService;
        this.waitlistMapper = waitlistMapper;
        this.maintenanceService = maintenanceService;
        this.clock = clock;
    }

    @BeforeEach
    void setUp() {
        now = LocalDateTime.now(clock).withNano(0);
        String token = UUID.randomUUID().toString();
        userId = insertUser("hint-" + token + "@example.com");
        otherUserId = insertUser("hint-other-" + token + "@example.com");
        categoryId = insertAndReturnId("""
                INSERT INTO activity_category (name, sort_order, status)
                VALUES (?, 0, 'ENABLED')
                """, "截止提示-" + token);
        venueId = insertAndReturnId("""
                INSERT INTO venue (name, city, address, contact_phone, status)
                VALUES (?, '测试城市', '测试路1号', '10000000000', 'ENABLED')
                """, "截止提示场馆-" + token);
        activityId = insertAndReturnId("""
                INSERT INTO activity
                    (category_id, venue_id, creator_id, title, summary, description, status, published_at)
                VALUES (?, ?, ?, ?, '截止提示测试', '仅用于集成测试', 'PUBLISHED', ?)
                """, categoryId, venueId, userId, "截止提示活动-" + token, now.minusDays(2));
        sessionId = insertAndReturnId("""
                INSERT INTO activity_session
                    (activity_id, start_time, end_time, booking_start_time, booking_end_time,
                     capacity, remaining_capacity, status)
                VALUES (?, ?, ?, ?, ?, 1, 1, 'SCHEDULED')
                """, activityId, now.plusDays(2), now.plusDays(2).plusHours(2),
                now.minusDays(1), now.plusDays(1));
    }

    @Test
    @DisplayName("已经截止但尚未清理时返回提示，不改WAITING、不扣名额、不创建订单")
    void list_shouldShowClosedHintWithoutPersistingChanges() {
        LocalDateTime deadline = now.minusMinutes(1);
        closeBooking(deadline);
        long entryId = insertWaiting(userId);
        var query = new WaitlistQuery(WaitlistStatus.WAITING, 1, 10);
        var before = snapshot();

        var mappedRows = waitlistMapper.selectPageForUser(userId, query, 0L);
        var response = waitlistService.listWaitlists(userId, query);

        assertEquals(deadline, mappedRows.getFirst().getBookingEndTime());
        assertEquals(1, response.total());
        var record = response.records().getFirst();
        assertAll(
                () -> assertEquals(entryId, record.id()),
                () -> assertEquals("候补已截止", record.statusHint()),
                () -> assertEquals(WaitlistStatus.WAITING, record.status()),
                () -> assertNull(record.processedAt()),
                () -> assertNull(record.reservationOrderId()),
                () -> assertTrue(record.venueName().startsWith("截止提示场馆-")));
        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("尚未截止时无额外提示，列表仍按当前用户隔离")
    void list_shouldKeepOpenHintEmptyAndRespectOwnership() {
        long ownEntryId = insertWaiting(userId);
        long otherEntryId = insertWaiting(otherUserId);
        var query = new WaitlistQuery(WaitlistStatus.WAITING, 1, 10);
        var before = snapshot();

        var ownPage = waitlistService.listWaitlists(userId, query);
        var otherPage = waitlistService.listWaitlists(otherUserId, query);

        assertEquals(1, ownPage.total());
        assertEquals(ownEntryId, ownPage.records().getFirst().id());
        assertNull(ownPage.records().getFirst().statusHint());
        assertEquals(1, otherPage.total());
        assertEquals(otherEntryId, otherPage.records().getFirst().id());
        assertNull(otherPage.records().getFirst().statusHint());
        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("历史终态不被截止提示覆盖，EXPIRED筛选仍只匹配真实失效记录")
    void list_shouldPreserveHistoryAndFilterByPersistedStatus() {
        closeBooking(now.minusMinutes(1));
        // 曾经候补成功后又取消预约，再次候补时，旧成功记录仍需要保留
        long orderId = insertAndReturnId("""
                INSERT INTO reservation_order
                    (user_id, session_id, status, reserved_at, cancelled_at)
                VALUES (?, ?, 'CANCELLED', ?, ?)
                """, userId, sessionId, now.minusHours(2), now.minusHours(1));
        long successId = insertTerminal(WaitlistStatus.SUCCESS, orderId, null);
        long failedId = insertTerminal(WaitlistStatus.FAILED, null, "场次曾取消");
        long cancelledId = insertTerminal(WaitlistStatus.CANCELLED, null, null);
        long expiredId = insertTerminal(WaitlistStatus.EXPIRED, null, null);
        long waitingId = insertWaiting(userId);
        var before = snapshot();

        var all = waitlistService.listWaitlists(userId, new WaitlistQuery(null, 1, 10));
        var expired = waitlistService.listWaitlists(userId, new WaitlistQuery(WaitlistStatus.EXPIRED, 1, 10));
        var waiting = waitlistService.listWaitlists(userId, new WaitlistQuery(WaitlistStatus.WAITING, 1, 10));

        assertEquals(5, all.total());
        for (var record : all.records()) {
            if (record.status() == WaitlistStatus.WAITING) {
                assertEquals(waitingId, record.id());
                assertEquals("候补已截止", record.statusHint());
                assertNull(record.processedAt());
            } else {
                assertNull(record.statusHint());
                assertEquals(now.minusHours(2), record.processedAt());
            }
        }
        var recordsById = all.records().stream().collect(
                Collectors.toMap(record -> record.id(), record -> record));
        assertEquals(orderId, recordsById.get(successId).reservationOrderId());
        assertEquals("场次曾取消", recordsById.get(failedId).failureReason());
        assertEquals(WaitlistStatus.CANCELLED, recordsById.get(cancelledId).status());
        assertEquals(1, expired.total());
        assertEquals(expiredId, expired.records().getFirst().id());
        assertEquals(1, waiting.total());
        assertEquals(waitingId, waiting.records().getFirst().id());
        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("清理任务写入EXPIRED后再查询，展示真实终态且不再附加截止提示")
    void list_shouldReflectMaintenanceResultWithoutDoingMaintenanceItself() {
        closeBooking(now.minusMinutes(1));
        long entryId = insertWaiting(userId);
        var query = new WaitlistQuery(null, 1, 10);
        var before = snapshot();

        var waiting = waitlistService.listWaitlists(userId, query).records().getFirst();

        assertEquals(WaitlistStatus.WAITING, waiting.status());
        assertEquals("候补已截止", waiting.statusHint());
        assertEquals(before, snapshot());

        // 只有显式调用写入服务才改变状态，列表查询本身不负责清理
        assertEquals(1, maintenanceService.settleSession(sessionId));
        var afterMaintenance = snapshot();
        var expired = waitlistService.listWaitlists(userId, query).records().getFirst();

        assertEquals(entryId, expired.id());
        assertEquals(WaitlistStatus.EXPIRED, expired.status());
        assertNotNull(expired.processedAt());
        assertNull(expired.statusHint());
        assertEquals(afterMaintenance, snapshot());
        assertEquals(0, maintenanceService.settleSession(sessionId));
    }

    @AfterEach
    void tearDown() {
        if (sessionId != null) {
            jdbcTemplate.update("DELETE FROM waitlist_entry WHERE session_id = ?", sessionId);
            jdbcTemplate.update("DELETE FROM reservation_order WHERE session_id = ?", sessionId);
            jdbcTemplate.update("DELETE FROM activity_session WHERE id = ?", sessionId);
        }
        if (activityId != null) {
            jdbcTemplate.update("DELETE FROM activity WHERE id = ?", activityId);
        }
        if (venueId != null) {
            jdbcTemplate.update("DELETE FROM venue WHERE id = ?", venueId);
        }
        if (categoryId != null) {
            jdbcTemplate.update("DELETE FROM activity_category WHERE id = ?", categoryId);
        }
        if (otherUserId != null) {
            jdbcTemplate.update("DELETE FROM app_user WHERE id = ?", otherUserId);
        }
        if (userId != null) {
            jdbcTemplate.update("DELETE FROM app_user WHERE id = ?", userId);
        }
    }

    private long insertUser(String email) {
        return insertAndReturnId("""
                INSERT INTO app_user (email, password_hash, display_name, system_role, status)
                VALUES (?, 'integration-test-password', '截止提示测试用户', 'USER', 'ENABLED')
                """, email);
    }

    private long insertWaiting(Long ownerId) {
        return insertAndReturnId("""
                INSERT INTO waitlist_entry (user_id, session_id, status, joined_at)
                VALUES (?, ?, 'WAITING', ?)
                """, ownerId, sessionId, now.minusMinutes(30));
    }

    private long insertTerminal(WaitlistStatus status, Long orderId, String failureReason) {
        return insertAndReturnId("""
                INSERT INTO waitlist_entry
                    (user_id, session_id, status, joined_at, processed_at, reservation_order_id, failure_reason)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, userId, sessionId, status.name(), now.minusHours(3), now.minusHours(2),
                orderId, failureReason);
    }

    private void closeBooking(LocalDateTime deadline) {
        jdbcTemplate.update("UPDATE activity_session SET booking_end_time = ? WHERE id = ?", deadline, sessionId);
    }

    private DatabaseSnapshot snapshot() {
        return new DatabaseSnapshot(
                jdbcTemplate.queryForList("SELECT * FROM waitlist_entry WHERE session_id = ? ORDER BY id", sessionId),
                jdbcTemplate.queryForList("SELECT * FROM activity_session WHERE id = ?", sessionId),
                jdbcTemplate.queryForList("SELECT * FROM reservation_order WHERE session_id = ? ORDER BY id", sessionId));
    }

    /** 查询前后的完整行快照，用于发现状态、名额、订单和更新时间的意外变更 */
    private record DatabaseSnapshot(List<Map<String, Object>> waitlists,
                                    List<Map<String, Object>> sessions,
                                    List<Map<String, Object>> orders) {}

    private long insertAndReturnId(String sql, Object... parameters) {
        var keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(index + 1, parameters[index]);
            }
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("测试数据插入后未返回主键");
        }
        return key.longValue();
    }
}
