package com.localhub.activitychange;

import com.localhub.activity.dto.UpdateActivityRequest;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activity.service.ActivityService;
import com.localhub.activitychange.domain.ActivityChange;
import com.localhub.activitychange.mapper.ActivityChangeMapper;
import com.localhub.activitysession.dto.UpdateActivitySessionRequest;
import com.localhub.activitysession.dto.CreateActivitySessionRequest;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.activitysession.service.ActivitySessionService;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.GlobalExceptionHandler;
import com.localhub.notification.domain.Notification;
import com.localhub.notification.dto.NotificationQuery;
import com.localhub.notification.mapper.NotificationMapper;
import com.localhub.notification.service.NotificationService;
import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.service.OutboxEventProcessingService;
import com.localhub.reservation.dto.CreateReservationRequest;
import com.localhub.reservation.service.ReservationService;
import com.localhub.venue.dto.UpdateVenueRequest;
import com.localhub.venue.mapper.VenueMapper;
import com.localhub.venue.service.VenueService;
import com.localhub.waitlist.service.WaitlistAllocationService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.sql.Statement;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 真实MySQL回归，不执行DDL，不使用包住整项测试的大事务
 * 数据库缺少本轮结构时明确跳过，不能将跳过当作事务或并发验证通过
 */
@Tag("integration")
@ActiveProfiles("local")
@Import(ActivityChangesIT.TimeConfiguration.class)
@SpringBootTest(properties = {"localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false"})
class ActivityChangesIT {
    private static final Instant INSTANT = Instant.parse("2026-11-03T02:00:00.123Z");
    private static final Clock CLOCK = Clock.fixed(
            INSTANT,
            ZoneId.of("Asia/Shanghai")
    );
    private static final AtomicReference<Instant> TIME = new AtomicReference<>(INSTANT);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final String SECRET = newSecret();
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ActivityService activities;
    @Autowired private ActivitySessionService sessions;
    @Autowired private NotificationService notifications;
    @Autowired private OutboxEventProcessingService processor;
    @Autowired private WaitlistAllocationService allocation;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private ActivitySessionMapper sessionMapper;
    @Autowired private ActivityMapper activityMapper;
    @Autowired private VenueService venueService;
    @Autowired private VenueMapper venueMapper;
    @Autowired private ReservationService reservations;
    @MockitoSpyBean private ActivityChangeMapper changes;
    @MockitoSpyBean private OutboxEventMapper events;
    @MockitoSpyBean private NotificationMapper notificationMapper;
    private Long activityId;
    private Long sessionId;
    private Long categoryId;
    private Long venueId;
    private Long userA;
    private Long userB;
    private Long waitlistId;
    private Long newVenueId;
    private boolean workersStopped = true;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add(
                "localhub.jwt.secret-base64",
                () -> SECRET
        );
    }

    @BeforeEach
    void prepareOnlyWhenSchemaIsReady() {
        TIME.set(INSTANT);
        int table = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables "
                        + "WHERE table_schema=DATABASE() AND table_name='activity_change'",
                Integer.class
        );
        int column = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns "
                        + "WHERE table_schema=DATABASE() AND table_name='notification' AND column_name='occurred_at'",
                Integer.class
        );
        Assumptions.assumeTrue(
                table == 1 && column == 1,
                "请先手工执行schema.sql中的activity_change建表和notification.occurred_at升级，本测试不执行DDL"
        );
        String key = UUID.randomUUID().toString().replace(
                "-",
                ""
        );
        userA = insert(
                "INSERT INTO app_user(email,password_hash,display_name) VALUES (?,'fixture',?)",
                "change-a+" + key + "@example.com",
                "change_a_" + key
        );
        userB = insert(
                "INSERT INTO app_user(email,password_hash,display_name) VALUES (?,'fixture',?)",
                "change-b+" + key + "@example.com",
                "change_b_" + key
        );
        categoryId = insert(
                "INSERT INTO activity_category(name) VALUES (?)",
                "change_" + key
        );
        venueId = insert("INSERT INTO venue(name,city,address,contact_phone) VALUES ('测试A馆','杭州','测试路1号','10086')");
        activityId = insert(
                """
                    INSERT INTO activity(category_id,venue_id,creator_id,title,summary,description,status,published_at)
                    VALUES (?,?,?,'原活动名称','测试简介','专属回归数据','PUBLISHED',?)
                    """,
                categoryId,
                venueId,
                userA,
                NOW.minusDays(1)
        );
        sessionId = insert(
                """
                    INSERT INTO activity_session(activity_id,start_time,end_time,booking_start_time,booking_end_time,
                        location_detail,capacity,remaining_capacity)
                    VALUES (?,?,?,?,?,'201',2,1)
                    """,
                activityId,
                NOW.plusDays(2),
                NOW.plusDays(2).plusHours(2),
                NOW.minusDays(1),
                NOW.plusDays(1)
        );
        insert(
                "INSERT INTO reservation_order(user_id,session_id) VALUES (?,?)",
                userA,
                sessionId
        );
        waitlistId = insert(
                "INSERT INTO waitlist_entry(user_id,session_id) VALUES (?,?)",
                userB,
                sessionId
        );
    }

    @AfterEach
    void cleanupOnlyOwnedRows() {
        if (userA == null) return;
        assertTrue(
                workersStopped,
                "工作线程仍可能持有数据，保留测试数据，不执行清理"
        );
        // 专属用户只在本项测试内使用，四个后台任务均关闭
        jdbc.update(
                "DELETE FROM notification WHERE user_id IN (?,?)",
                userA,
                userB
        );
        jdbc.update(
                "DELETE FROM outbox_event WHERE CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.userId')) AS UNSIGNED) IN (?,?)",
                userA,
                userB
        );
        if (activityId != null) {
            jdbc.update(
                    "DELETE FROM activity_change WHERE activity_id=?",
                    activityId
            );
            jdbc.update(
                    "DELETE FROM waitlist_entry WHERE session_id IN (SELECT id FROM activity_session WHERE activity_id=?)",
                    activityId
            );
            jdbc.update(
                    "DELETE FROM reservation_order WHERE session_id IN (SELECT id FROM activity_session WHERE activity_id=?)",
                    activityId
            );
            jdbc.update(
                    "DELETE FROM activity_session WHERE activity_id=?",
                    activityId
            );
            jdbc.update(
                    "DELETE FROM activity WHERE id=?",
                    activityId
            );
        }
        if (venueId != null) jdbc.update(
                "DELETE FROM venue WHERE id=?",
                venueId
        );
        if (newVenueId != null) jdbc.update(
                "DELETE FROM venue WHERE id=?",
                newVenueId
        );
        if (categoryId != null) jdbc.update(
                "DELETE FROM activity_category WHERE id=?",
                categoryId
        );
        jdbc.update(
                "DELETE FROM app_user WHERE id IN (?,?)",
                userA,
                userB
        );
    }

    @Test
    void rename_shouldCommitFrozenReceiversAndNotifyWithoutRequeryingMembership() {
        rename("新活动名称");
        assertEquals(
                1L,
                changeCount()
        );
        assertEquals(
                2,
                ownedEvents().size()
        );
        // 事件已经登记后用户取消，不会抹掉此前真实发生的变更通知
        jdbc.update(
                "UPDATE reservation_order SET status='CANCELLED',cancelled_at=? WHERE user_id=? AND session_id=?",
                NOW,
                userA,
                sessionId
        );
        for (String id : ownedEvents()) assertTrue(processor.processOne(processor.claim(id)));
        assertEquals(
                2,
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notification WHERE user_id IN (?,?)",
                        Integer.class,
                        userA,
                        userB
                )
        );
        assertNull(processor.claim(ownedEvents().getFirst()));
        assertEquals(
                2,
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notification WHERE user_id IN (?,?)",
                        Integer.class,
                        userA,
                        userB
                )
        );
    }

    @Test
    void changeRecordOrEventFailure_shouldRollbackActivityAndAudit() {
        doReturn(0).when(events).insert(any(OutboxEvent.class));
        assertThrows(
                BusinessException.class,
                () -> rename("不能提交的名称")
        );
        assertEquals(
                "原活动名称",
                title()
        );
        assertEquals(
                0L,
                changeCount()
        );
        assertEquals(
                0,
                ownedEvents().size()
        );
    }

    @Test
    void auditInsertFailure_shouldRollbackBusinessUpdate() {
        doReturn(0).when(changes).insert(any(ActivityChange.class));
        assertThrows(
                BusinessException.class,
                () -> rename("不能提交的名称")
        );
        assertEquals(
                "原活动名称",
                title()
        );
        assertEquals(
                0,
                ownedEvents().size()
        );
    }

    @Test
    void expiredWaiting_shouldBeExcludedAndRescheduleShouldNotReopenBooking() {
        jdbc.update(
                "UPDATE activity_session SET booking_end_time=? WHERE id=?",
                NOW.minusMinutes(1),
                sessionId
        );
        sessions.updateSession(
                activityId,
                sessionId,
                new UpdateActivitySessionRequest(
                        NOW.plusDays(3),
                        NOW.plusDays(3).plusHours(2),
                        NOW.minusDays(1),
                        NOW.minusMinutes(1),
                        "301",
                        2,
                        "改期"
                ),
                userA
        );
        assertEquals(
                1,
                ownedEvents().size()
        );
        assertEquals(
                "WAITING",
                jdbc.queryForObject(
                        "SELECT status FROM waitlist_entry WHERE id=?",
                        String.class,
                        waitlistId
                )
        );
        assertEquals(
                1,
                jdbc.queryForObject(
                        "SELECT remaining_capacity FROM activity_session WHERE id=?",
                        Integer.class,
                        sessionId
                )
        );
        assertEquals(
                NOW.minusMinutes(1),
                jdbc.queryForObject(
                        "SELECT booking_end_time FROM activity_session WHERE id=?",
                        LocalDateTime.class,
                        sessionId
                )
        );
    }

    @Test
    void cancelledParticipantBeforeChange_shouldNotReceiveNotification() {
        jdbc.update(
                "UPDATE reservation_order SET status='CANCELLED',cancelled_at=? WHERE user_id=? AND session_id=?",
                NOW,
                userA,
                sessionId
        );
        rename("新名称");
        assertEquals(
                1,
                ownedEvents().size()
        );
        assertEquals(
                userB.toString(),
                jdbc.queryForObject(
                        "SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.userId')) "
                                + "FROM outbox_event WHERE id=?",
                        String.class,
                        ownedEvents().getFirst()
                )
        );
    }

    @Test
    void lateOlderNotice_shouldSortByBusinessTimeNotInsertTime() {
        rename("第一个名称");
        String first = ownedEvents().stream().filter(id -> eventUser(id).equals(userA)).findFirst().orElseThrow();
        TIME.set(INSTANT.plusSeconds(60));
        rename("第二个名称");
        String second = ownedEvents().stream().filter(id -> eventUser(id).equals(userA) && !id.equals(first)).findFirst().orElseThrow();
        TIME.set(INSTANT.plusSeconds(120));
        assertTrue(processor.processOne(processor.claim(second)));
        assertTrue(processor.processOne(processor.claim(first)));
        var page = notifications.listNotifications(
                userA,
                new NotificationQuery(
                        null,
                        1,
                        10
                )
        );
        assertTrue(page.records().getFirst().content().contains("第二个名称"));
        assertTrue(page.records().get(1).content().contains("第一个名称"));
        assertTrue(page.records().getFirst().occurredAt().isAfter(page.records().get(1).occurredAt()));
    }

    @Test
    void notificationFailure_shouldNotUndoAlreadyCommittedArrangement() {
        rename("已提交名称");
        String id = ownedEvents().getFirst();
        doReturn(0).when(notificationMapper).insert(any(Notification.class));
        var claim = processor.claim(id);
        assertNotNull(claim);
        assertThrows(
                BusinessException.class,
                () -> processor.processOne(claim)
        );
        assertEquals(
                "已提交名称",
                title()
        );
        assertEquals(
                "PENDING",
                jdbc.queryForObject(
                        "SELECT status FROM outbox_event WHERE id=?",
                        String.class,
                        id
                )
        );
        assertEquals(
                0,
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notification WHERE user_id IN (?,?)",
                        Integer.class,
                        userA,
                        userB
                )
        );
    }

    @Test
    void relocation_shouldChangeVenueAndPositionsTogetherAndGuardCatalog() {
        assertThrows(
                BusinessException.class,
                () -> venueService.updateVenue(
                        venueId,
                        new UpdateVenueRequest(
                                "偷偷改名",
                                "杭州",
                                null,
                                "测试路1号",
                                null,
                                "10086"
                        )
                )
        );
        newVenueId = insert("INSERT INTO venue(name,city,address,contact_phone) VALUES ('测试B馆','杭州','测试路2号','10086')");
        Map<Long, String> locations = new HashMap<>();
        locations.put(
                sessionId,
                null
        );
        activities.updateActivity(
                activityId,
                new UpdateActivityRequest(
                        null,
                        newVenueId,
                        null,
                        null,
                        null,
                        null,
                        "场馆维护",
                        locations
                ),
                userA
        );
        assertEquals(
                newVenueId,
                jdbc.queryForObject(
                        "SELECT venue_id FROM activity WHERE id=?",
                        Long.class,
                        activityId
                )
        );
        assertNull(jdbc.queryForObject(
                "SELECT location_detail FROM activity_session WHERE id=?",
                String.class,
                sessionId
        ));
        assertEquals(
                1L,
                changeCount()
        );
        assertEquals(
                2,
                ownedEvents().size()
        );
    }

    @Test
    void deadOlderEvent_shouldNotPreventNewChangeNotification() {
        rename("较早名称");
        String older = ownedEvents().stream().filter(id -> eventUser(id).equals(userA)).findFirst().orElseThrow();
        jdbc.update(
                "UPDATE outbox_event SET status='DEAD',retry_count=5 WHERE id=?",
                older
        );
        TIME.set(INSTANT.plusSeconds(60));
        rename("最新名称");
        String newer = ownedEvents().stream().filter(id -> eventUser(id).equals(userA) && !id.equals(older)).findFirst().orElseThrow();
        assertTrue(processor.processOne(processor.claim(newer)));
        assertEquals(
                "DEAD",
                jdbc.queryForObject(
                        "SELECT status FROM outbox_event WHERE id=?",
                        String.class,
                        older
                )
        );
    }

    @Test
    void renameRacingAllocation_shouldIncludeNewlyConfirmedUserAfterLockWait() throws Exception {
        assertNull(race(
                this::lockSessionForParticipation,
                () -> assertTrue(allocation.allocateOne(sessionId)),
                () -> rename("并发变更名称")
        ));
        assertEquals(
                2,
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM outbox_event WHERE event_type='ACTIVITY_CHANGED' "
                                + "AND CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.userId')) AS UNSIGNED) IN (?,?)",
                        Integer.class,
                        userA,
                        userB
                )
        );
        assertEquals(
                "SUCCESS",
                jdbc.queryForObject(
                        "SELECT status FROM waitlist_entry WHERE id=?",
                        String.class,
                        waitlistId
                )
        );
    }

    @Test
    void renameRacingReservation_shouldIncludeBookingCommittedDuringWait() throws Exception {
        jdbc.update(
                "DELETE FROM waitlist_entry WHERE id=?",
                waitlistId
        );
        assertNull(race(
                this::lockSessionForParticipation,
                () -> reservations.createReservation(
                        userB,
                        new CreateReservationRequest(sessionId),
                        "0"
                ),
                () -> rename("预约并发变更")
        ));
        assertEquals(
                2,
                ownedEvents().size()
        );
    }

    @Test
    void renameRacingCancellation_shouldExcludeCancellationCommittedDuringWait() throws Exception {
        Long orderId = jdbc.queryForObject(
                "SELECT id FROM reservation_order WHERE user_id=? AND session_id=?",
                Long.class,
                userA,
                sessionId
        );
        assertNull(race(
                this::lockSessionForParticipation,
                () -> reservations.cancelReservation(
                        userA,
                        orderId,
                        "0"
                ),
                () -> rename("取消并发变更")
        ));
        assertEquals(
                1,
                ownedEvents().size()
        );
        assertEquals(
                userB,
                eventUser(ownedEvents().getFirst())
        );
    }

    @Test
    void rescheduleRacingReservation_shouldPreserveNewlyDeductedCapacity() throws Exception {
        jdbc.update(
                "DELETE FROM waitlist_entry WHERE id=?",
                waitlistId
        );
        assertNull(race(
                this::lockSessionForParticipation,
                () -> reservations.createReservation(
                        userB,
                        new CreateReservationRequest(sessionId),
                        "0"
                ),
                () -> sessions.updateSession(
                        activityId,
                        sessionId,
                        new UpdateActivitySessionRequest(
                                NOW.plusDays(3),
                                NOW.plusDays(3).plusHours(2),
                                NOW.minusDays(1),
                                NOW.plusDays(1),
                                "301",
                                2,
                                "改期"
                        ),
                        userA
                )
        ));
        assertEquals(
                0,
                jdbc.queryForObject(
                        "SELECT remaining_capacity FROM activity_session WHERE id=?",
                        Integer.class,
                        sessionId
                )
        );
        assertEquals(
                2,
                ownedEvents().size()
        );
    }

    @Test
    void publicationFirst_shouldPreventWaitingVenueEditorFromBypassingNotice() throws Exception {
        makeDraftWithoutParticipants();
        Throwable error = race(
                () -> venueMapper.selectByIdForUpdate(venueId),
                () -> activities.publishActivity(activityId),
                () -> venueService.updateVenue(
                        venueId,
                        venueEdit("新场馆名称")
                )
        );
        assertInstanceOf(
                BusinessException.class,
                error
        );
        assertEquals(
                "测试A馆",
                jdbc.queryForObject(
                        "SELECT name FROM venue WHERE id=?",
                        String.class,
                        venueId
                )
        );
        assertEquals(
                "PUBLISHED",
                jdbc.queryForObject(
                        "SELECT status FROM activity WHERE id=?",
                        String.class,
                        activityId
                )
        );
    }

    @Test
    void venueEditFirst_shouldLetPublicationUseLatestVenueInformation() throws Exception {
        makeDraftWithoutParticipants();
        assertNull(race(
                () -> venueMapper.selectByIdForUpdate(venueId),
                () -> venueService.updateVenue(
                        venueId,
                        venueEdit("发布前的新名称")
                ),
                () -> activities.publishActivity(activityId)
        ));
        assertEquals(
                "发布前的新名称",
                jdbc.queryForObject(
                        "SELECT name FROM venue WHERE id=?",
                        String.class,
                        venueId
                )
        );
        assertEquals(
                "PUBLISHED",
                jdbc.queryForObject(
                        "SELECT status FROM activity WHERE id=?",
                        String.class,
                        activityId
                )
        );
    }

    @Test
    void relocationFirst_shouldGuardNewVenueAgainstWaitingCatalogEdit() throws Exception {
        newVenueId = insert("INSERT INTO venue(name,city,address,contact_phone) VALUES ('测试B馆','杭州','测试路2号','10086')");
        Throwable error = race(
                () -> venueMapper.selectByIdForUpdate(newVenueId),
                () -> activities.updateActivity(
                        activityId,
                        new UpdateActivityRequest(
                                null,
                                newVenueId,
                                null,
                                null,
                                null,
                                null,
                                "换场馆",
                                Collections.singletonMap(
                                        sessionId,
                                        null
                                )
                        ),
                        userA
                ),
                () -> venueService.updateVenue(
                        newVenueId,
                        new UpdateVenueRequest(
                                "事后修改B馆",
                                "杭州",
                                null,
                                "测试路2号",
                                null,
                                "10086"
                        )
                )
        );
        assertInstanceOf(
                BusinessException.class,
                error
        );
        assertEquals(
                "测试B馆",
                jdbc.queryForObject(
                        "SELECT name FROM venue WHERE id=?",
                        String.class,
                        newVenueId
                )
        );
        assertEquals(
                2,
                ownedEvents().size()
        );
    }

    @Test
    void differentSessionUpdate_shouldFinishWhileFirstSessionIsLocked() throws Exception {
        Long secondId = sessions.createSession(
                activityId,
                newSessionRequest("第二场次")
        ).id();
        whileFirstSessionIsLocked(() -> sessions.updateSession(
                activityId,
                secondId,
                new UpdateActivitySessionRequest(
                        NOW.plusDays(2),
                        NOW.plusDays(2).plusHours(2),
                        NOW.minusDays(1),
                        NOW.plusDays(1),
                        "新的第二场次位置",
                        2,
                        "仅修改第二场次"
                ),
                userA
        ));
        assertEquals(
                "新的第二场次位置",
                jdbc.queryForObject(
                        "SELECT location_detail FROM activity_session WHERE id=?",
                        String.class,
                        secondId
                )
        );
    }

    @Test
    void differentSessionReservation_shouldFinishWhileFirstSessionIsLocked() throws Exception {
        Long secondId = sessions.createSession(
                activityId,
                newSessionRequest("独立预约场次")
        ).id();
        whileFirstSessionIsLocked(() -> reservations.createReservation(
                userB,
                new CreateReservationRequest(secondId),
                "0"
        ));
        assertEquals(
                1,
                jdbc.queryForObject(
                        "SELECT remaining_capacity FROM activity_session WHERE id=?",
                        Integer.class,
                        secondId
                )
        );
    }

    @Test
    void sessionCreation_shouldNotWaitForUnrelatedExistingSessionLock() throws Exception {
        whileFirstSessionIsLocked(() -> sessions.createSession(
                activityId,
                newSessionRequest("新增场次")
        ));
        assertEquals(
                2,
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM activity_session WHERE activity_id=?",
                        Integer.class,
                        activityId
                )
        );
    }

    @Test
    void concurrentFirstSessions_shouldNotNeedAnEmptyRangeLock() throws Exception {
        makeDraftWithoutParticipants();
        jdbc.update(
                "DELETE FROM activity_session WHERE id=?",
                sessionId
        );
        var pool = Executors.newFixedThreadPool(2);
        var bothHoldingSharedGate = new CountDownLatch(2);
        workersStopped = false;
        try {
            Callable<Long> create = () -> transactionTemplate().execute(status -> {
                activityMapper.selectByIdForShare(activityId);
                bothHoldingSharedGate.countDown();
                await(bothHoldingSharedGate);
                return sessions.createSession(
                        activityId,
                        newSessionRequest("并发首批场次")
                ).id();
            });
            Future<Long> first = pool.submit(create);
            Future<Long> second = pool.submit(create);
            assertNotEquals(
                    first.get(
                            10,
                            TimeUnit.SECONDS
                    ),
                    second.get(
                            10,
                            TimeUnit.SECONDS
                    )
            );
            assertEquals(
                    2,
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM activity_session WHERE activity_id=?",
                            Integer.class,
                            activityId
                    )
            );
        } finally {
            stopWorkers(pool);
        }
    }

    @Test
    void exclusiveActivityGate_shouldFreezeRecipientsUntilChangeCommits() throws Exception {
        jdbc.update(
                "DELETE FROM waitlist_entry WHERE id=?",
                waitlistId
        );
        assertNull(race(
                () -> activityMapper.selectByIdForUpdate(activityId),
                () -> rename("先变更再预约"),
                () -> reservations.createReservation(
                        userB,
                        new CreateReservationRequest(sessionId),
                        "0"
                )
        ));
        assertEquals(
                1,
                ownedEvents().size()
        );
        assertEquals(
                userA,
                eventUser(ownedEvents().getFirst())
        );
        assertEquals(
                2,
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM reservation_order WHERE session_id=? AND status='CONFIRMED'",
                        Integer.class,
                        sessionId
                )
        );
    }

    @Test
    void lockingReads_shouldBypassSessionCacheAndUseDeclaredIsolation() {
        assertTrue(assertInstanceOf(
                AbstractPlatformTransactionManager.class,
                transactions
        )
                .isValidateExistingTransaction());
        transactionTemplate().executeWithoutResult(status -> {
            assertEquals(
                    "READ-COMMITTED",
                    jdbc.queryForObject(
                            "SELECT @@transaction_isolation",
                            String.class
                    )
            );
            var first = activityMapper.selectByIdForShare(activityId);
            first.setTitle("只修改内存对象");
            // 同一SqlSession、同一语句和参数，也必须重新访问数据库
            assertEquals(
                    "原活动名称",
                    activityMapper.selectByIdForShare(activityId).getTitle()
            );
            var plan = jdbc.queryForList(
                    "EXPLAIN FORMAT=TRADITIONAL SELECT id FROM activity WHERE id=? FOR SHARE",
                    activityId
            );
            System.out.println("LOCK_EXPLAIN activity=" + plan);
            assertEquals(
                    "PRIMARY",
                    plan.getFirst().get("key")
            );
            try {
                var modes = jdbc.queryForList(
                        """
                        SELECT LOCK_MODE FROM performance_schema.data_locks
                        WHERE OBJECT_SCHEMA=DATABASE() AND OBJECT_NAME='activity'
                            AND INDEX_NAME='PRIMARY' AND LOCK_DATA=?
                        """,
                        String.class,
                        activityId.toString()
                );
                System.out.println("LOCK_OBSERVATION activity shared modes=" + modes);
                if (!modes.isEmpty()) {
                    assertTrue(modes.stream().anyMatch(mode -> mode.startsWith("S") && mode.contains("REC_NOT_GAP")));
                }
            } catch (DataAccessException unavailable) {
                System.out.println("LOCK_OBSERVATION unavailable=" + unavailable.getClass().getSimpleName());
            }
        });
        var incompatible = transactionTemplate();
        incompatible.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        assertThrows(
                IllegalTransactionStateException.class,
                () -> incompatible.executeWithoutResult(
                status -> rename("不应提交")
        )
        );
        assertEquals(
                0,
                changeCount()
        );
    }

    @Test
    void importantChange_shouldActuallyStartReadCommittedAtServiceProxy() {
        var observed = new AtomicReference<String>();
        doAnswer(call -> {
            observed.set(jdbc.queryForObject(
                    "SELECT @@transaction_isolation",
                    String.class
            ));
            // Mapper是接口代理，返回0注入登记失败，不尝试调用不存在的Java方法体
            return 0;
        }).when(changes).insert(any(ActivityChange.class));
        assertThrows(
                BusinessException.class,
                () -> rename("隔离级别探针")
        );
        assertEquals(
                "READ-COMMITTED",
                observed.get()
        );
        assertEquals(
                0,
                changeCount()
        );
    }

    @Test
    void scheduleSql_shouldOnlyWriteInventoryWhenCapacityActuallyChanges() {
        makeDraftWithoutParticipants();
        transactionTemplate().executeWithoutResult(status -> {
            activityMapper.selectByIdForShare(activityId);
            var session = sessionMapper.selectByIdForUpdate(
                    activityId,
                    sessionId
            );
            session.setRemainingCapacity(0);
            assertEquals(
                    1,
                    sessionMapper.updateScheduledSession(
                            session,
                            false
                    )
            );
            assertEquals(
                    2,
                    jdbc.queryForObject(
                            "SELECT remaining_capacity FROM activity_session WHERE id=?",
                            Integer.class,
                            sessionId
                    )
            );
            session.setCapacity(3);
            session.setRemainingCapacity(3);
            assertEquals(
                    1,
                    sessionMapper.updateScheduledSession(
                            session,
                            true
                    )
            );
            assertEquals(
                    3,
                    jdbc.queryForObject(
                            "SELECT remaining_capacity FROM activity_session WHERE id=?",
                            Integer.class,
                            sessionId
                    )
            );
        });
    }

    @Test
    void realLockTimeout_shouldRollbackWholeTransactionAndMapTo409() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        workersStopped = false;
        String probeId = UUID.randomUUID().toString();
        try {
            transactionTemplate().executeWithoutResult(status -> {
                activityMapper.selectByIdForUpdate(activityId);
                Future<Throwable> failure = pool.submit(() -> {
                    try {
                        transactionTemplate().executeWithoutResult(inner -> withShortLockTimeout(() -> {
                            // 故障注入探针：验证锁等待失败后，之前的写入也会一起回滚
                            LocalDateTime utc = LocalDateTime.ofInstant(
                                    INSTANT,
                                    ZoneOffset.UTC
                            );
                            jdbc.update(
                                    """
                                    INSERT INTO outbox_event(id,event_type,dedup_key,payload,status,retry_count,
                                        next_retry_at,created_at,updated_at)
                                    VALUES (?,'WAITLIST_SUCCESS',?,?,'PENDING',0,?,?,?)
                                    """,
                                    probeId,
                                    "lock-probe:" + probeId,
                                    "{\"userId\":" + userB + "}",
                                    utc,
                                    utc,
                                    utc
                            );
                            reservations.createReservation(
                                    userB,
                                    new CreateReservationRequest(sessionId),
                                    "0"
                            );
                        }));
                        return null;
                    } catch (RuntimeException error) {
                        return error;
                    }
                });
                Throwable error = get(failure);
                var lockFailure = assertInstanceOf(
                        PessimisticLockingFailureException.class,
                        error
                );
                assertEquals(
                        409,
                        new GlobalExceptionHandler().handleLockConflict(lockFailure).getStatusCode().value()
                );
            });
            assertEquals(
                    0,
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM outbox_event WHERE id=?",
                            Integer.class,
                            probeId
                    )
            );
            assertEquals(
                    1,
                    jdbc.queryForObject(
                            "SELECT remaining_capacity FROM activity_session WHERE id=?",
                            Integer.class,
                            sessionId
                    )
            );
            assertEquals(
                    1,
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM reservation_order WHERE session_id=?",
                            Integer.class,
                            sessionId
                    )
            );
        } finally {
            stopWorkers(pool);
        }
    }

    @Test
    void controlledDeadlock_shouldRollbackVictimAndKeepWinnerAtomic() throws Exception {
        newVenueId = insert("INSERT INTO venue(name,city,address,contact_phone) VALUES ('死锁实验B馆','杭州','测试路2号','10086')");
        Long secondId = sessions.createSession(
                activityId,
                newSessionRequest("死锁回滚探针场次")
        ).id();
        var pool = Executors.newFixedThreadPool(2);
        var eachHoldingFirstLock = new CountDownLatch(2);
        workersStopped = false;
        try {
            Future<Throwable> first = pool.submit(() -> deadlockProbe(
                    venueId,
                    newVenueId,
                    sessionId,
                    eachHoldingFirstLock
            ));
            Future<Throwable> second = pool.submit(() -> deadlockProbe(
                    newVenueId,
                    venueId,
                    secondId,
                    eachHoldingFirstLock
            ));
            Throwable firstFailure = first.get(
                    10,
                    TimeUnit.SECONDS
            );
            Throwable secondFailure = second.get(
                    10,
                    TimeUnit.SECONDS
            );
            assertTrue((firstFailure == null) != (secondFailure == null));
            var failure = assertInstanceOf(
                    PessimisticLockingFailureException.class,
                    firstFailure == null ? secondFailure : firstFailure
            );
            assertEquals(
                    409,
                    new GlobalExceptionHandler().handleLockConflict(failure).getStatusCode().value()
            );
            assertEquals(
                    firstFailure == null ? 0 : 1,
                    jdbc.queryForObject(
                            "SELECT remaining_capacity FROM activity_session WHERE id=?",
                            Integer.class,
                            sessionId
                    )
            );
            assertEquals(
                    secondFailure == null ? 0 : 2,
                    jdbc.queryForObject(
                            "SELECT remaining_capacity FROM activity_session WHERE id=?",
                            Integer.class,
                            secondId
                    )
            );
            assertEquals(
                    0,
                    changeCount()
            );
            assertTrue(ownedEvents().isEmpty());
        } finally {
            stopWorkers(pool);
        }
    }

    /** 故意采用相反顺序制造数据库死锁，只用于验证回滚与异常翻译，不代表生产路径 */
    private Throwable deadlockProbe(
            Long firstVenue,
            Long secondVenue,
            Long probeSession,
            CountDownLatch ready
    ) {
        try {
            transactionTemplate().executeWithoutResult(status -> withShortLockTimeout(() -> {
                jdbc.update(
                        "UPDATE activity_session SET remaining_capacity=0 WHERE id=?",
                        probeSession
                );
                venueMapper.selectByIdForUpdate(firstVenue);
                ready.countDown();
                await(ready);
                venueMapper.selectByIdForUpdate(secondVenue);
            }));
            return null;
        } catch (RuntimeException error) {
            return error;
        }
    }

    /** 只改变本次测试连接的会话设置，退出前恢复，不修改数据库全局参数 */
    private void withShortLockTimeout(Runnable operation) {
        Integer previous = jdbc.queryForObject(
                "SELECT @@session.innodb_lock_wait_timeout",
                Integer.class
        );
        jdbc.execute("SET SESSION innodb_lock_wait_timeout=2");
        try {
            operation.run();
        } finally {
            jdbc.execute("SET SESSION innodb_lock_wait_timeout=" + previous);
        }
    }

    /** 主事务一直占用第一个场次，竞争操作必须在它释放之前完成 */
    private void whileFirstSessionIsLocked(Callable<?> operation) throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        workersStopped = false;
        try {
            transactionTemplate().executeWithoutResult(status -> {
                lockSessionForParticipation();
                get(pool.submit(operation));
            });
        } finally {
            stopWorkers(pool);
        }
    }

    private CreateActivitySessionRequest newSessionRequest(String location) {
        return new CreateActivitySessionRequest(
                NOW.plusDays(2),
                NOW.plusDays(2).plusHours(2),
                NOW.minusDays(1),
                NOW.plusDays(1),
                location,
                2
        );
    }

    private void stopWorkers(ExecutorService pool) throws InterruptedException {
        pool.shutdownNow();
        workersStopped = pool.awaitTermination(
                15,
                TimeUnit.SECONDS
        );
        assertTrue(
                workersStopped,
                "线程未结束，不能删除仍在使用的测试数据"
        );
    }

    private void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(
                    5,
                    TimeUnit.SECONDS
            ));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(error);
        }
    }

    private <T> T get(Future<T> future) {
        try {
            return future.get(
                    10,
                    TimeUnit.SECONDS
            );
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(error);
        } catch (ExecutionException | TimeoutException error) {
            throw new IllegalStateException(error);
        }
    }

    /** 主线程持有业务锁，启动竞争者后先提交另一笔业务，再检查竞争者的最新状态判断 */
    private Throwable race(
            Runnable acquireLock,
            Runnable commitFirst,
            Runnable competingOperation
    ) throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        var started = new CountDownLatch(1);
        workersStopped = false;
        List<Future<Throwable>> futures = new ArrayList<>();
        try {
            transactionTemplate().executeWithoutResult(status -> {
                acquireLock.run();
                futures.add(pool.submit(() -> {
                    started.countDown();
                    try {
                        competingOperation.run();
                        return null;
                    }
                    catch (RuntimeException e) {
                        return e;
                    }
                }));
                try {
                    assertTrue(started.await(
                            5,
                            TimeUnit.SECONDS
                    ));
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                // 只检查持锁期间没有提前完成，不把该等待值当作性能指标
                assertThrows(
                        TimeoutException.class,
                        () -> futures.getFirst().get(
                                200,
                                TimeUnit.MILLISECONDS
                        )
                );
                commitFirst.run();
            });
            return futures.getFirst().get(
                    10,
                    TimeUnit.SECONDS
            );
        } finally {
            pool.shutdownNow();
            workersStopped = pool.awaitTermination(
                    15,
                    TimeUnit.SECONDS
            );
            assertTrue(
                    workersStopped,
                    "工作线程未停止，不能清理仍在使用的数据"
            );
        }
    }

    private void makeDraftWithoutParticipants() {
        jdbc.update(
                "DELETE FROM waitlist_entry WHERE session_id=?",
                sessionId
        );
        jdbc.update(
                "DELETE FROM reservation_order WHERE session_id=?",
                sessionId
        );
        jdbc.update(
                "UPDATE activity_session SET remaining_capacity=capacity WHERE id=?",
                sessionId
        );
        jdbc.update(
                "UPDATE activity SET status='DRAFT',published_at=NULL WHERE id=?",
                activityId
        );
    }

    /** 与生产写入口一致，测试外层事务不能使用默认或其他隔离级别 */
    private TransactionTemplate transactionTemplate() {
        var template = new TransactionTemplate(transactions);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template;
    }

    /** 测试夹具也遵守先活动共享锁、后场次锁的顺序 */
    private void lockSessionForParticipation() {
        activityMapper.selectByIdForShare(activityId);
        sessionMapper.selectBySessionIdForUpdate(sessionId);
    }

    private UpdateVenueRequest venueEdit(String name) {
        return new UpdateVenueRequest(
                name,
                "杭州",
                null,
                "测试路1号",
                null,
                "10086"
        );
    }

    private void rename(String title) {
        activities.updateActivity(
                activityId,
                new UpdateActivityRequest(
                        null,
                        null,
                        title,
                        null,
                        null,
                        null,
                        "测试安排变更",
                        null
                ),
                userA
        );
    }

    private long changeCount() {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM activity_change WHERE activity_id=?",
                Long.class,
                activityId
        );
    }
    private String title() {
        return jdbc.queryForObject(
                "SELECT title FROM activity WHERE id=?",
                String.class,
                activityId
        );
    }
    private Long eventUser(String id) {
        return jdbc.queryForObject(
                "SELECT CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.userId')) AS UNSIGNED) FROM outbox_event WHERE id=?",
                Long.class,
                id
        );
    }
    private List<String> ownedEvents() {
        return jdbc.queryForList(
                "SELECT id FROM outbox_event WHERE CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.userId')) AS UNSIGNED) IN (?,?) ORDER BY id",
                String.class,
                userA,
                userB
        );
    }

    private long insert(
            String sql,
            Object... args
    ) {
        var holder = new GeneratedKeyHolder();
        jdbc.update(
                connection -> {
                    var statement = connection.prepareStatement(
                        sql,
                        Statement.RETURN_GENERATED_KEYS
                );
                    for (int i = 0; i < args.length; i++) statement.setObject(
                        i + 1,
                        args[i]
                );
                    return statement;
                },
                holder
        );
        return Objects.requireNonNull(holder.getKey()).longValue();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TimeConfiguration {
        @Bean @Primary Clock activityChangeClock() {
            return new Clock() {
                @Override public ZoneId getZone() {
                    return ZoneId.of("Asia/Shanghai");
                }
                @Override public Clock withZone(ZoneId zone) {
                    return Clock.fixed(
                            TIME.get(),
                            zone
                    );
                }
                @Override public Instant instant() {
                    return TIME.get();
                }
            };
        }
    }

    private static String newSecret() {
        byte[] bytes = new byte[64];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
