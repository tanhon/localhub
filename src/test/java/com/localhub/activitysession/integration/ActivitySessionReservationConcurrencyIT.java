package com.localhub.activitysession.integration;

import java.util.concurrent.Callable;
import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.auth.service.TokenRevocationService;
import com.localhub.user.domain.SystemRole;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import com.localhub.activity.domain.Activity;
import com.localhub.activity.domain.ActivityStatus;
import com.localhub.activity.dto.UpdateActivityRequest;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activity.service.ActivityService;
import com.localhub.activitysession.domain.ActivitySession;
import com.localhub.activitysession.dto.CreateActivitySessionRequest;
import com.localhub.activitysession.dto.UpdateActivitySessionRequest;
import com.localhub.activitysession.mapper.ActivitySessionMapper;
import com.localhub.activitysession.service.ActivitySessionService;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.reservation.domain.ReservationStatus;
import com.localhub.reservation.dto.CreateReservationRequest;
import com.localhub.reservation.dto.ReservationResponse;
import com.localhub.reservation.dto.ReservationQuery;
import com.localhub.reservation.service.ReservationService;
import com.localhub.waitlist.dto.CreateWaitlistRequest;
import com.localhub.waitlist.dto.WaitlistQuery;
import com.localhub.waitlist.domain.WaitlistStatus;
import com.localhub.waitlist.service.WaitlistService;
import com.localhub.waitlist.service.WaitlistMaintenanceService;
import com.localhub.waitlist.mapper.WaitlistEntryMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 使用真实MySQL验证场次写操作与预约事务之间的行锁协调
 *
 * <p>类名使用 {@code IT} 结尾，普通 {@code mvn test} 不会自动运行
 */
@Tag("integration")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("local")
@SpringBootTest(properties = {
                "localhub.waitlist.maintenance.enabled=false",
                "localhub.waitlist.allocation.enabled=false",
                "localhub.outbox.processing.enabled=false"
        })
@DisplayName("场次与预约事务集成测试")
class ActivitySessionReservationConcurrencyIT {

    private static final long WAIT_SECONDS = 5;
    private static final long BLOCK_CHECK_MILLIS = 500;

    private final ActivitySessionService activitySessionService;
    private final ReservationService reservationService;
    private final ActivitySessionMapper activitySessionMapper;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final WaitlistService waitlistService;
    private final WaitlistMaintenanceService maintenanceService;
    private final WaitlistEntryMapper waitlistEntryMapper;
    private final ActivityService activityService;
    private final ActivityMapper activityMapper;
    private final List<Long> extraUserIds = new ArrayList<>();

    @Autowired private MockMvc mvc;
    @Autowired private JwtTokenIssuer issuer;
    @MockitoBean private TokenRevocationService tokenRevocations;

    private TestFixture fixture;

    @Autowired
    ActivitySessionReservationConcurrencyIT(
            ActivitySessionService activitySessionService,
            ReservationService reservationService,
            ActivitySessionMapper activitySessionMapper,
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            Clock clock,
            WaitlistService waitlistService,
            WaitlistMaintenanceService maintenanceService,
            WaitlistEntryMapper waitlistEntryMapper,
            ActivityService activityService,
            ActivityMapper activityMapper
    ) {
        this.activitySessionService = activitySessionService;
        this.reservationService = reservationService;
        this.activitySessionMapper = activitySessionMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.clock = clock;
        this.waitlistService = waitlistService;
        this.maintenanceService = maintenanceService;
        this.waitlistEntryMapper = waitlistEntryMapper;
        this.activityService = activityService;
        this.activityMapper = activityMapper;
    }

    @BeforeEach
    void setUp() {
        fixture = createFixture();
    }

    @ParameterizedTest
    @ValueSource(strings = {"reserve", "cancelReservation", "joinWaitlist", "leaveWaitlist"})
    void passwordChangeDuringSessionLockWaitRejectsOldHttpWrite(String operation) throws Exception {
        long session = fixture.sessionId();
        long owner = fixture.userId();
        long actor = operation.endsWith("Waitlist") ? createExtraUser() : owner;
        Long order = operation.equals("reserve") ? null : createConfirmedReservation(0);
        Long entry = null;
        MockHttpServletRequestBuilder request;
        switch (operation) {
            case "reserve" -> request = post("/api/reservations");
            case "cancelReservation" -> {
                waitlistService.apply(createExtraUser(), new CreateWaitlistRequest(session), "0");
                request = post("/api/reservations/{id}/cancel", order);
            }
            case "joinWaitlist" -> request = post("/api/waitlists");
            case "leaveWaitlist" -> {
                entry = waitlistService.apply(actor, new CreateWaitlistRequest(session), "0").id();
                request = post("/api/waitlists/{id}/cancel", entry);
            }
            default -> throw new AssertionError(operation);
        }
        request.contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":" + session + "}")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + issuer.issueAccessToken(actor, SystemRole.USER, 0L).getTokenValue());

        int expectedWaiting = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM waitlist_entry WHERE session_id=? AND status='WAITING'", Integer.class, session);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> http = transactionTemplate.execute(tx -> {
                activitySessionMapper.selectBySessionIdForUpdate(session);
                Future<Integer> pending = pool.submit(() -> mvc.perform(request).andReturn().getResponse().getStatus());
                awaitDatabaseWaitOnCurrentConnection();
                // 第三个连接独立提交改密，第一条事务仍持有场次锁。
                Future<Integer> update = pool.submit(() -> changeTestPassword(actor));
                assertEquals(1, org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> update.get(WAIT_SECONDS, TimeUnit.SECONDS)));
                return pending;
            });
            assertEquals(401, http.get(WAIT_SECONDS, TimeUnit.SECONDS));
            assertSessionState(1, order == null ? 1 : 0, order == null ? 0 : 1);
            if (order != null) {
                assertReservationState(order, ReservationStatus.CONFIRMED, false);
                assertEquals(0, jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM outbox_event WHERE dedup_key=?", Integer.class,
                        "WAITLIST_CAPACITY_AVAILABLE:" + order));
            }
            assertEquals(expectedWaiting, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM waitlist_entry WHERE session_id=? AND status='WAITING'", Integer.class, session));
            if (entry != null) {
                assertEquals("WAITING", jdbcTemplate.queryForObject(
                        "SELECT status FROM waitlist_entry WHERE id=?", String.class, entry));
            }
        } finally {
            shutdown(pool);
        }
    }

    @Test
    void passwordChangeWaitsForAuthenticatedCancellationToCommit() throws Exception {
        long order = createConfirmedReservation(0);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> update = transactionTemplate.execute(tx -> {
                reservationService.cancelReservation(fixture.userId(), order, "0");
                Future<Integer> pending = pool.submit(() -> changeTestPassword(fixture.userId()));
                awaitDatabaseWaitOnCurrentConnection();
                return pending;
            });
            assertEquals(1, update.get(WAIT_SECONDS, TimeUnit.SECONDS));
            assertReservationState(order, ReservationStatus.CANCELLED, true);
            assertSessionState(1, 1, 0);
        } finally {
            shutdown(pool);
        }
    }

    private int changeTestPassword(long user) {
        return jdbcTemplate.update("UPDATE app_user SET password_hash=? WHERE id=?", UUID.randomUUID().toString(), user);
    }

    /** 确认另一条 MySQL 连接确实在等本事务的锁，再推进并发步骤。 */
    private void awaitDatabaseWaitOnCurrentConnection() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM performance_schema.data_lock_waits w
                        JOIN performance_schema.threads t ON t.thread_id=w.blocking_thread_id
                        WHERE t.processlist_id=CONNECTION_ID()
                    )
                    """, Boolean.class))) return;
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("未观察到等待本事务的数据库行锁");
    }

    @Test
    @DisplayName("局部修改真正清除数据库封面且不修改活动状态和创建者")
    void activityPatchShouldClearCoverInDatabase() {
        jdbcTemplate.update(
                "UPDATE activity SET cover_url = '/old.jpg' WHERE id = ?",
                fixture.activityId()
        );
        activityService.updateActivity(
                fixture.activityId(),
                new UpdateActivityRequest(
                        null,
                        null,
                        "  更新后的活动标题  ",
                        null,
                        null,
                        "   ",
                        "更新名称",
                        null
                ),
                fixture.userId()
        );

        Activity saved = activityMapper.selectById(fixture.activityId());
        assertAll(
                () -> assertEquals(
                        "更新后的活动标题",
                        saved.getTitle()
                ),
                () -> assertNull(saved.getCoverUrl()),
                () -> assertEquals(
                        ActivityStatus.PUBLISHED,
                        saved.getStatus()
                ),
                () -> assertEquals(
                        fixture.userId(),
                        saved.getCreatorId()
                )
        );
    }

    @Test
    @DisplayName("局部更新不覆盖其他请求已经修改的字段")
    void partialUpdateShouldPreserveOtherCommittedFields() {
        Activity stale = activityMapper.selectById(fixture.activityId());
        stale.setTitle("本次只更新标题");
        UpdateActivityRequest request = new UpdateActivityRequest(
                null,
                null,
                "本次只更新标题",
                null,
                null,
                null
        );
        jdbcTemplate.update(
                "UPDATE activity SET summary = '其他请求的新简介' WHERE id = ?",
                fixture.activityId()
        );

        assertEquals(
                1,
                activityMapper.updateEditableFields(
                        stale,
                        request
                )
        );

        Activity saved = activityMapper.selectById(fixture.activityId());
        assertEquals(
                "其他请求的新简介",
                saved.getSummary()
        );
        assertEquals(
                "本次只更新标题",
                saved.getTitle()
        );
    }

    @Test
    @DisplayName("旧的已发布实体不能修改已经取消的活动")
    void stalePublishedEntityShouldNotOverwriteCancellation() {
        Activity stale = activityMapper.selectById(fixture.activityId());
        String originalTitle = stale.getTitle();
        activityService.cancelActivity(fixture.activityId());
        stale.setTitle("不应该保存的旧请求");

        assertEquals(
                0,
                activityMapper.updateEditableFields(
                        stale,
                        new UpdateActivityRequest(
                                null,
                                null,
                                stale.getTitle(),
                                null,
                                null,
                                null
                        )
                )
        );
        Activity saved = activityMapper.selectById(fixture.activityId());
        assertEquals(
                ActivityStatus.CANCELLED,
                saved.getStatus()
        );
        assertEquals(
                originalTitle,
                saved.getTitle()
        );
    }

    @Test
    @DisplayName("旧的草稿实体不能修改已经发布的活动，重复发布条件更新返回0")
    void staleDraftEntityShouldNotOverwritePublication() {
        makeActivityDraft();
        Activity stale = activityMapper.selectById(fixture.activityId());
        activityService.publishActivity(fixture.activityId());
        stale.setTitle("不应该保存的草稿修改");

        assertEquals(
                0,
                activityMapper.updateEditableFields(
                        stale,
                        new UpdateActivityRequest(
                                null,
                                null,
                                stale.getTitle(),
                                null,
                                null,
                                null
                        )
                )
        );
        assertEquals(
                0,
                activityMapper.publishDraft(
                        fixture.activityId(),
                        LocalDateTime.now(clock)
                )
        );
        assertEquals(
                ActivityStatus.PUBLISHED,
                activityMapper.selectById(fixture.activityId()).getStatus()
        );
    }

    @Test
    @DisplayName("预约先提交时整体取消等待并拒绝，不能漏看等锁期间的预约")
    void activityCancellationShouldSeeReservationCommittedWhileWaiting() throws Exception {
        BusinessException failure = assertSecondOperationWaitsAndFails(
                () -> reservationService.createReservation(
                        fixture.userId(),
                        new CreateReservationRequest(fixture.sessionId()),
                        "0"
                ),
                () -> activityService.cancelActivity(fixture.activityId())
        );

        assertEquals(
                "活动的未来场次已有用户预约，暂时不能直接取消",
                failure.getMessage()
        );
        assertEquals(
                ActivityStatus.PUBLISHED,
                activityMapper.selectById(fixture.activityId()).getStatus()
        );
        assertSessionState(
                1,
                0,
                1L
        );
    }

    @Test
    @DisplayName("候补先提交时整体取消等待并拒绝，不能漏看新提交的候补")
    void activityCancellationShouldSeeWaitlistCommittedWhileWaiting() throws Exception {
        jdbcTemplate.update(
                "UPDATE activity_session SET remaining_capacity = 0 WHERE id = ?",
                fixture.sessionId()
        );
        BusinessException failure = assertSecondOperationWaitsAndFails(
                () -> waitlistService.apply(
                        fixture.userId(),
                        new CreateWaitlistRequest(fixture.sessionId()),
                        "0"
                ),
                () -> activityService.cancelActivity(fixture.activityId())
        );

        assertEquals(
                "活动的未来场次仍有用户候补，暂时不能直接取消",
                failure.getMessage()
        );
        assertEquals(
                ActivityStatus.PUBLISHED,
                activityMapper.selectById(fixture.activityId()).getStatus()
        );
        assertEquals(
                1L,
                waitlistEntryMapper.countWaitingBySessionId(fixture.sessionId())
        );
    }

    @Test
    @DisplayName("单场次取消先完成时修改等待并拒绝，不能把已取消状态改回正常")
    void sessionUpdateShouldFailAfterSessionCancellation() throws Exception {
        assertSecondOperationWaitsAndFails(
                () -> activitySessionService.cancelSession(
                        fixture.activityId(),
                        fixture.sessionId()
                ),
                () -> activitySessionService.updateSession(
                        fixture.activityId(),
                        fixture.sessionId(),
                        updateRequest(2),
                        fixture.userId()
                )
        );

        assertEquals(
                "CANCELLED",
                jdbcTemplate.queryForObject(
                        "SELECT status FROM activity_session WHERE id = ?",
                        String.class,
                        fixture.sessionId()
                )
        );
        assertSessionState(
                1,
                1,
                0L
        );
    }

    @Test
    @DisplayName("整体取消先执行时预约等待并拒绝，不生成遗漏的有效订单")
    void reservationShouldFailAfterActivityCancellation() throws Exception {
        assertSecondOperationWaitsAndFails(
                () -> activityService.cancelActivity(fixture.activityId()),
                () -> reservationService.createReservation(
                        fixture.userId(),
                        new CreateReservationRequest(fixture.sessionId()),
                        "0"
                )
        );

        assertEquals(
                ActivityStatus.CANCELLED,
                activityMapper.selectById(fixture.activityId()).getStatus()
        );
        assertSessionState(
                1,
                1,
                0L
        );
    }

    @Test
    @DisplayName("整体取消期间新增场次等待，取消提交后不能插入新场次")
    void sessionCreationShouldFailAfterActivityCancellation() throws Exception {
        BusinessException failure = assertSecondOperationWaitsAndFails(
                () -> activityService.cancelActivity(fixture.activityId()),
                () -> activitySessionService.createSession(
                        fixture.activityId(),
                        new CreateActivitySessionRequest(
                                fixture.startTime(),
                                fixture.endTime(),
                                fixture.bookingStartTime(),
                                fixture.bookingEndTime(),
                                "测试新场次",
                                2
                        )
                )
        );

        assertEquals(
                "已取消的活动不能新增场次",
                failure.getMessage()
        );
        assertEquals(
                1L,
                jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM activity_session WHERE activity_id = ?",
                        Long.class,
                        fixture.activityId()
                )
        );
    }

    @Test
    @DisplayName("发布先执行时删除草稿场次等待，发布后不能删除最后一个场次")
    void draftSessionDeletionShouldFailAfterPublication() throws Exception {
        makeActivityDraft();
        BusinessException failure = assertSecondOperationWaitsAndFails(
                () -> activityService.publishActivity(fixture.activityId()),
                () -> activitySessionService.deleteDraftSession(
                        fixture.activityId(),
                        fixture.sessionId()
                )
        );

        assertEquals(
                "只有草稿活动的场次可以删除",
                failure.getMessage()
        );
        assertEquals(
                ActivityStatus.PUBLISHED,
                activityMapper.selectById(fixture.activityId()).getStatus()
        );
    }

    @Test
    @DisplayName("最后一个草稿场次先删除时发布等待，不能发布没有场次的活动")
    void publicationShouldFailAfterLastSessionDeletion() throws Exception {
        makeActivityDraft();
        BusinessException failure = assertSecondOperationWaitsAndFails(
                () -> activitySessionService.deleteDraftSession(
                        fixture.activityId(),
                        fixture.sessionId()
                ),
                () -> activityService.publishActivity(fixture.activityId())
        );

        assertEquals(
                "活动至少需要一个可预约的未来场次才能发布",
                failure.getMessage()
        );
        assertEquals(
                ActivityStatus.DRAFT,
                activityMapper.selectById(fixture.activityId()).getStatus()
        );
    }

    /** 将本测试的活动改为草稿，复用隔离数据验证发布与删除的竞争 */
    private void makeActivityDraft() {
        jdbcTemplate.update(
                "UPDATE activity SET status = 'DRAFT', published_at = NULL WHERE id = ?",
                fixture.activityId()
        );
    }

    /**
     * 保持第一个业务事务未提交，验证第二个业务等待锁后依据新状态拒绝操作
     *
     * @param firstOperation 先执行并保持事务的业务
     * @param secondOperation 预期在等待后发生业务冲突的操作
     * @return 第二个操作返回的业务冲突
     * @throws Exception 等待超时或工作线程出现非预期错误
     */
    private BusinessException assertSecondOperationWaitsAndFails(
            Runnable firstOperation,
            Runnable secondOperation
    ) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch firstFinished = new CountDownLatch(1);
        CountDownLatch allowCommit = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        try {
            Future<?> first = pool.submit(() -> transactionTemplate.execute(status -> {
                firstOperation.run();
                firstFinished.countDown();
                await(allowCommit);
                return null;
            }));
            assertTrue(firstFinished.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));
            Future<?> second = pool.submit(() -> {
                secondStarted.countDown();
                secondOperation.run();
            });
            assertTrue(secondStarted.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));
            assertThrows(
                    TimeoutException.class,
                    () -> second.get(
                            BLOCK_CHECK_MILLIS,
                            TimeUnit.MILLISECONDS
                    )
            );

            allowCommit.countDown();
            first.get(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            );
            ExecutionException failure = assertThrows(
                    ExecutionException.class,
                    () -> second.get(
                            WAIT_SECONDS,
                            TimeUnit.SECONDS
                    )
            );
            BusinessException business = assertInstanceOf(
                    BusinessException.class,
                    failure.getCause()
            );
            assertEquals(
                    ErrorCode.CONFLICT,
                    business.getErrorCode()
            );
            return business;
        } finally {
            allowCommit.countDown();
            shutdown(pool);
        }
    }

    @Test
    @DisplayName("我的预约按用户和状态筛选并稳定分页，活动取消后历史仍可见")
    void reservationListShouldFilterOwnerStatusAndPaginate() {
        long confirmedId = createConfirmedReservation(0);
        LocalDateTime reservedAt = jdbcTemplate.queryForObject(
                "SELECT reserved_at FROM reservation_order WHERE id = ?",
                LocalDateTime.class,
                confirmedId
        );
        long cancelledId = insertAndReturnId(
                """
                INSERT INTO reservation_order (user_id, session_id, status, reserved_at, cancelled_at)
                VALUES (?, ?, 'CANCELLED', ?, ?)
                """,
                fixture.userId(),
                fixture.sessionId(),
                reservedAt,
                reservedAt.plusMinutes(1)
        );
        jdbcTemplate.update(
                "UPDATE activity SET status = 'CANCELLED' WHERE id = ?",
                fixture.activityId()
        );

        var first = reservationService.listReservations(
                fixture.userId(),
                new ReservationQuery(
                        null,
                        1,
                        1
                )
        );
        var second = reservationService.listReservations(
                fixture.userId(),
                new ReservationQuery(
                        null,
                        2,
                        1
                )
        );
        assertEquals(
                2,
                first.total()
        );
        assertEquals(
                2,
                first.totalPages()
        );
        assertEquals(
                cancelledId,
                first.records().getFirst().id()
        );
        assertEquals(
                confirmedId,
                second.records().getFirst().id()
        );
        var item = first.records().getFirst();
        assertEquals(
                fixture.activityId(),
                item.activityId()
        );
        assertEquals(
                fixture.sessionId(),
                item.sessionId()
        );
        assertEquals(
                jdbcTemplate.queryForObject(
                        "SELECT title FROM activity WHERE id = ?",
                        String.class,
                        fixture.activityId()
                ),
                item.activityTitle()
        );
        assertEquals(
                jdbcTemplate.queryForObject(
                        "SELECT name FROM venue WHERE id = ?",
                        String.class,
                        fixture.venueId()
                ),
                item.venueName()
        );
        assertEquals(
                fixture.startTime().withNano(0),
                item.startTime().withNano(0)
        );
        assertEquals(
                fixture.endTime().withNano(0),
                item.endTime().withNano(0)
        );
        assertEquals(
                ReservationStatus.CANCELLED,
                item.status()
        );
        assertEquals(
                reservedAt.plusMinutes(1),
                item.cancelledAt()
        );

        var filtered = reservationService.listReservations(
                fixture.userId(),
                new ReservationQuery(
                        ReservationStatus.CONFIRMED,
                        1,
                        10
                )
        );
        assertEquals(
                1,
                filtered.total()
        );
        assertEquals(
                confirmedId,
                filtered.records().getFirst().id()
        );
        assertEquals(
                0,
                reservationService.listReservations(
                        fixture.userId(),
                        new ReservationQuery(
                                ReservationStatus.COMPLETED,
                                1,
                                10
                        )
                ).total()
        );
        assertTrue(reservationService.listReservations(
                fixture.userId(),
                new ReservationQuery(
                        null,
                        3,
                        1
                )
        ).records().isEmpty());
        assertEquals(
                0,
                reservationService.listReservations(
                        Long.MAX_VALUE,
                        new ReservationQuery(
                                null,
                                1,
                                10
                        )
                ).total()
        );
    }

    @AfterEach
    void tearDown() {
        if (fixture == null) {
            return;
        }
        var ownedUsers = new ArrayList<>(extraUserIds);
        ownedUsers.add(fixture.userId());
        for (Long owner : ownedUsers) {
            jdbcTemplate.update(
                    "DELETE FROM notification WHERE user_id=?",
                    owner
            );
            jdbcTemplate.update(
                    "DELETE FROM outbox_event WHERE CAST(JSON_UNQUOTE(JSON_EXTRACT(payload,'$.userId')) AS UNSIGNED)=?",
                    owner
            );
        }
        jdbcTemplate.update(
                "DELETE FROM activity_change WHERE activity_id=?",
                fixture.activityId()
        );
        jdbcTemplate.update(
                "DELETE FROM waitlist_entry WHERE session_id = ?",
                fixture.sessionId()
        );
        jdbcTemplate.update(
                "DELETE FROM reservation_order WHERE session_id = ?",
                fixture.sessionId()
        );
        jdbcTemplate.update(
                "DELETE FROM activity_session WHERE activity_id = ?",
                fixture.activityId()
        );
        jdbcTemplate.update(
                "DELETE FROM activity WHERE id = ?",
                fixture.activityId()
        );
        jdbcTemplate.update(
                "DELETE FROM venue WHERE id = ?",
                fixture.venueId()
        );
        jdbcTemplate.update(
                "DELETE FROM activity_category WHERE id = ?",
                fixture.categoryId()
        );
        jdbcTemplate.update(
                "DELETE FROM app_user WHERE id = ?",
                fixture.userId()
        );
        for (Long userId : extraUserIds) {
            jdbcTemplate.update(
                    "DELETE FROM app_user WHERE id = ?",
                    userId
            );
        }
    }

    @Test
    @DisplayName("满员时申请保存WAITING但不扣名额，重复请求被拒绝")
    void waitlistShouldSaveWithoutDeductionAndRejectDuplicate() {
        createConfirmedReservation(0);
        long userId = createExtraUser();
        var response = waitlistService.apply(
                userId,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        assertNotNull(response.id());
        assertEquals(
                WaitlistStatus.WAITING,
                response.status()
        );
        assertEquals(
                "WAITING",
                jdbcTemplate.queryForObject(
                        "SELECT status FROM waitlist_entry WHERE id = ?",
                        String.class,
                        response.id()
                )
        );
        assertEquals(
                userId,
                jdbcTemplate.queryForObject(
                        "SELECT user_id FROM waitlist_entry WHERE id = ?",
                        Long.class,
                        response.id()
                )
        );
        assertEquals(
                response.joinedAt().withNano(0),
                jdbcTemplate.queryForObject(
                        "SELECT joined_at FROM waitlist_entry WHERE id = ?",
                        LocalDateTime.class,
                        response.id()
                ).withNano(0)
        );
        assertEquals(
                1L,
                countWaiting()
        );
        assertSessionState(
                1,
                0,
                1L
        );
        assertEquals(
                ErrorCode.CONFLICT,
                assertThrows(
                        BusinessException.class,
                        () -> waitlistService.apply(
                                userId,
                                new CreateWaitlistRequest(fixture.sessionId()),
                                "0"
                        )
                ).getErrorCode()
        );
        assertEquals(
                1L,
                countWaiting()
        );
    }

    @Test
    @DisplayName("已有有效预约的用户不能候补")
    void waitlistShouldRejectConfirmedUser() {
        createConfirmedReservation(0);
        assertThrows(
                BusinessException.class,
                () -> waitlistService.apply(
                        fixture.userId(),
                        new CreateWaitlistRequest(fixture.sessionId()),
                        "0"
                )
        );
        assertEquals(
                0L,
                countWaiting()
        );
        assertSessionState(
                1,
                0,
                1L
        );
    }

    @Test
    @DisplayName("释放的名额不能被普通预约抢走，后来的用户可以排到队尾")
    void releasedCapacityShouldRemainAvailableForExistingWaitlist() {
        long orderId = createConfirmedReservation(0);
        long firstUser = createExtraUser();
        waitlistService.apply(
                firstUser,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        reservationService.cancelReservation(
                fixture.userId(),
                orderId,
                "0"
        );

        assertEquals(
                ErrorCode.CONFLICT,
                assertThrows(
                        BusinessException.class,
                        () -> reservationService.createReservation(
                                firstUser,
                                new CreateReservationRequest(fixture.sessionId()),
                                "0"
                        )
                ).getErrorCode()
        );
        long laterUser = createExtraUser();
        waitlistService.apply(
                laterUser,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        assertEquals(
                2L,
                countWaiting()
        );
        assertSessionState(
                1,
                1,
                0L
        );
    }

    @Test
    @DisplayName("两个线程同时申请同一用户候补时只保存一条WAITING")
    void concurrentWaitlistShouldSaveOnlyOneEntry() throws Exception {
        createConfirmedReservation(0);
        long userId = createExtraUser();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> attempt = () -> {
                ready.countDown();
                await(start);
                try {
                    waitlistService.apply(
                            userId,
                            new CreateWaitlistRequest(fixture.sessionId()),
                            "0"
                    );
                    return true;
                } catch (BusinessException exception) {
                    assertEquals(
                            ErrorCode.CONFLICT,
                            exception.getErrorCode()
                    );
                    return false;
                }
            };
            Future<Boolean> first = pool.submit(attempt);
            Future<Boolean> second = pool.submit(attempt);
            assertTrue(ready.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));
            start.countDown();
            int successCount = (first.get(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ) ? 1 : 0)
                    + (second.get(
                            WAIT_SECONDS,
                            TimeUnit.SECONDS
                    ) ? 1 : 0);
            assertEquals(
                    1,
                    successCount
            );
            assertEquals(
                    1L,
                    countWaiting()
            );
            assertSessionState(
                    1,
                    0,
                    1L
            );
        } finally {
            start.countDown();
            shutdown(pool);
        }
    }

    @Test
    @DisplayName("已取消候补的历史记录不影响新申请，生成列仍防止重复WAITING")
    void terminatedWaitlistShouldAllowNewEntryWithoutOverwritingHistory() {
        createConfirmedReservation(0);
        long userId = createExtraUser();
        var old = waitlistService.apply(
                userId,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        var cancelled = waitlistService.cancel(
                userId,
                old.id(),
                "0"
        );
        assertEquals(
                WaitlistStatus.CANCELLED,
                cancelled.status()
        );
        assertNotNull(cancelled.processedAt());
        assertSessionState(
                1,
                0,
                1L
        );
        var current = waitlistService.apply(
                userId,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        assertTrue(current.id() > old.id());
        assertEquals(
                1L,
                countWaiting()
        );
        assertEquals(
                2L,
                jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM waitlist_entry WHERE session_id = ?",
                        Long.class,
                        fixture.sessionId()
                )
        );
        assertThrows(
                DuplicateKeyException.class,
                () -> jdbcTemplate.update(
                        """
                INSERT INTO waitlist_entry(user_id, session_id, status) VALUES (?, ?, 'WAITING')
                """,
                        userId,
                        fixture.sessionId()
                )
        );
    }

    @Test
    @DisplayName("同一用户并发预约与申请候补不会同时拥有有效订单和WAITING")
    void concurrentReservationAndWaitlistShouldNotCreateConflictingEligibility() throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> reservation = pool.submit(() -> {
                ready.countDown();
                await(start);
                return reservationService.createReservation(
                        fixture.userId(),
                        new CreateReservationRequest(fixture.sessionId()),
                        "0"
                );
            });
            Future<?> waitlist = pool.submit(() -> {
                ready.countDown();
                await(start);
                return assertThrows(
                        BusinessException.class,
                        () -> waitlistService.apply(
                                fixture.userId(),
                                new CreateWaitlistRequest(fixture.sessionId()),
                                "0"
                        )
                );
            });
            assertTrue(ready.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));
            start.countDown();
            reservation.get(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            );
            waitlist.get(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            );
            assertEquals(
                    0L,
                    countWaiting()
            );
            assertSessionState(
                    1,
                    0,
                    1L
            );
        } finally {
            start.countDown();
            shutdown(pool);
        }
    }

    private long countWaiting() {
        return jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM waitlist_entry WHERE session_id = ? AND status = 'WAITING'
                """,
                Long.class,
                fixture.sessionId()
        );
    }

    @Test
    @DisplayName("到期只把WAITING改为EXPIRED，保留其他终态并且不改变预约容量")
    void maintenanceShouldExpireOnlyWaitingAndKeepTerminalHistory() {
        long orderId = createConfirmedReservation(0);
        LocalDateTime now = LocalDateTime.now(clock);
        long successId = insertAndReturnId(
                """
                INSERT INTO waitlist_entry
                    (user_id, session_id, status, joined_at, processed_at, reservation_order_id)
                VALUES (?, ?, 'SUCCESS', ?, ?, ?)
                """,
                fixture.userId(),
                fixture.sessionId(),
                now.minusHours(1),
                now,
                orderId
        );
        long cancelledUser = createExtraUser();
        var cancelled = waitlistService.apply(
                cancelledUser,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        waitlistService.cancel(
                cancelledUser,
                cancelled.id(),
                "0"
        );
        var failed = waitlistService.apply(
                createExtraUser(),
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        jdbcTemplate.update(
                """
                UPDATE waitlist_entry SET status = 'FAILED', processed_at = ?, failure_reason = '历史失败原因'
                WHERE id = ?
                """,
                now,
                failed.id()
        );
        var expired = waitlistService.apply(
                createExtraUser(),
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        jdbcTemplate.update(
                """
                UPDATE waitlist_entry SET status = 'EXPIRED', processed_at = ? WHERE id = ?
                """,
                now,
                expired.id()
        );
        var first = waitlistService.apply(
                createExtraUser(),
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        var second = waitlistService.apply(
                createExtraUser(),
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        jdbcTemplate.update(
                "UPDATE activity_session SET booking_end_time = ? WHERE id = ?",
                now.minusSeconds(1),
                fixture.sessionId()
        );

        var targets = waitlistEntryMapper.selectSessionIdsNeedingSettlement(
                fixture.sessionId() - 1,
                LocalDateTime.now(clock),
                100
        );
        assertEquals(
                1L,
                targets.stream().filter(id -> id == fixture.sessionId()).count()
        );
        assertEquals(
                2,
                maintenanceService.settleSession(fixture.sessionId())
        );
        assertEquals(
                0,
                maintenanceService.settleSession(fixture.sessionId())
        );
        assertWaitlistTerminal(
                first.id(),
                "EXPIRED",
                null
        );
        assertWaitlistTerminal(
                second.id(),
                "EXPIRED",
                null
        );
        assertWaitlistTerminal(
                successId,
                "SUCCESS",
                null
        );
        assertWaitlistTerminal(
                cancelled.id(),
                "CANCELLED",
                null
        );
        assertWaitlistTerminal(
                failed.id(),
                "FAILED",
                "历史失败原因"
        );
        assertWaitlistTerminal(
                expired.id(),
                "EXPIRED",
                null
        );
        assertSessionState(
                1,
                0,
                1L
        );
    }

    @Test
    @DisplayName("活动取消后候补FAILED并记录原因，取消原因优先于时间失效")
    void maintenanceShouldFailWaitingForCancelledActivity() {
        createConfirmedReservation(0);
        var entry = waitlistService.apply(
                createExtraUser(),
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        jdbcTemplate.update(
                "UPDATE activity SET status = 'CANCELLED' WHERE id = ?",
                fixture.activityId()
        );
        jdbcTemplate.update(
                "UPDATE activity_session SET booking_end_time = ? WHERE id = ?",
                LocalDateTime.now(clock).minusSeconds(1),
                fixture.sessionId()
        );
        assertTrue(waitlistEntryMapper.selectSessionIdsNeedingSettlement(
                fixture.sessionId() - 1,
                LocalDateTime.now(clock),
                100
        ).contains(fixture.sessionId()));
        assertEquals(
                1,
                maintenanceService.settleSession(fixture.sessionId())
        );
        assertWaitlistTerminal(
                entry.id(),
                "FAILED",
                "活动已取消"
        );
        assertEquals(
                0,
                maintenanceService.settleSession(fixture.sessionId())
        );
        assertSessionState(
                1,
                0,
                1L
        );
    }

    @Test
    @DisplayName("场次取消后候补FAILED，已有预约不在此处理流程中修改")
    void maintenanceShouldFailWaitingForCancelledSession() {
        createConfirmedReservation(0);
        var entry = waitlistService.apply(
                createExtraUser(),
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        jdbcTemplate.update(
                "UPDATE activity_session SET status = 'CANCELLED' WHERE id = ?",
                fixture.sessionId()
        );
        assertEquals(
                1,
                maintenanceService.settleSession(fixture.sessionId())
        );
        assertWaitlistTerminal(
                entry.id(),
                "FAILED",
                "场次已取消"
        );
        assertSessionState(
                1,
                0,
                1L
        );
    }

    @Test
    @DisplayName("取消中状态暂不失败，确认取消后才处理")
    void maintenanceShouldWaitForConfirmedCancellation() {
        createConfirmedReservation(0);
        var entry = waitlistService.apply(
                createExtraUser(),
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        jdbcTemplate.update(
                """
                UPDATE activity_session SET status = 'CANCELLING', booking_end_time = ? WHERE id = ?
                """,
                LocalDateTime.now(clock).minusSeconds(1),
                fixture.sessionId()
        );
        assertTrue(!waitlistEntryMapper.selectSessionIdsNeedingSettlement(
                fixture.sessionId() - 1,
                LocalDateTime.now(clock),
                100
        ).contains(fixture.sessionId()));
        assertEquals(
                0,
                maintenanceService.settleSession(fixture.sessionId())
        );
        assertEquals(
                1L,
                countWaiting()
        );
        jdbcTemplate.update(
                "UPDATE activity_session SET status = 'CANCELLED' WHERE id = ?",
                fixture.sessionId()
        );
        assertEquals(
                1,
                maintenanceService.settleSession(fixture.sessionId())
        );
        assertWaitlistTerminal(
                entry.id(),
                "FAILED",
                "场次已取消"
        );
    }

    @Test
    @DisplayName("扫描后截止时间变化时锁内复核，不能依据旧扫描结果结束候补")
    void maintenanceShouldRecheckDeadlineAfterScan() {
        createConfirmedReservation(0);
        var entry = waitlistService.apply(
                createExtraUser(),
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        jdbcTemplate.update(
                "UPDATE activity_session SET booking_end_time = ? WHERE id = ?",
                LocalDateTime.now(clock).minusSeconds(1),
                fixture.sessionId()
        );
        assertTrue(waitlistEntryMapper.selectSessionIdsNeedingSettlement(
                fixture.sessionId() - 1,
                LocalDateTime.now(clock),
                100
        ).contains(fixture.sessionId()));
        jdbcTemplate.update(
                "UPDATE activity_session SET booking_end_time = ? WHERE id = ?",
                fixture.bookingEndTime(),
                fixture.sessionId()
        );
        assertEquals(
                0,
                maintenanceService.settleSession(fixture.sessionId())
        );
        assertEquals(
                1L,
                countWaiting()
        );
        assertNull(jdbcTemplate.queryForObject(
                "SELECT processed_at FROM waitlist_entry WHERE id = ?",
                LocalDateTime.class,
                entry.id()
        ));
    }

    @Test
    @DisplayName("并发到期处理只更新一次，多实例重复执行不会覆盖终态")
    void concurrentMaintenanceShouldSettleWaitingOnlyOnce() throws Exception {
        createConfirmedReservation(0);
        var entry = waitlistService.apply(
                createExtraUser(),
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        jdbcTemplate.update(
                "UPDATE activity_session SET booking_end_time = ? WHERE id = ?",
                LocalDateTime.now(clock).minusSeconds(1),
                fixture.sessionId()
        );
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> process = () -> {
                ready.countDown();
                await(start);
                return maintenanceService.settleSession(fixture.sessionId());
            };
            Future<Integer> first = pool.submit(process);
            Future<Integer> second = pool.submit(process);
            assertTrue(ready.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));
            start.countDown();
            assertEquals(
                    1,
                    first.get(
                            WAIT_SECONDS,
                            TimeUnit.SECONDS
                    )
                    + second.get(
                            WAIT_SECONDS,
                            TimeUnit.SECONDS
                    )
            );
            assertWaitlistTerminal(
                    entry.id(),
                    "EXPIRED",
                    null
            );
            assertSessionState(
                    1,
                    0,
                    1L
            );
        } finally {
            start.countDown();
            shutdown(pool);
        }
    }

    private void assertWaitlistTerminal(
            long entryId,
            String status,
            String reason
    ) {
        assertEquals(
                status,
                jdbcTemplate.queryForObject(
                        "SELECT status FROM waitlist_entry WHERE id = ?",
                        String.class,
                        entryId
                )
        );
        assertEquals(
                reason,
                jdbcTemplate.queryForObject(
                        "SELECT failure_reason FROM waitlist_entry WHERE id = ?",
                        String.class,
                        entryId
                )
        );
        assertNotNull(jdbcTemplate.queryForObject(
                "SELECT processed_at FROM waitlist_entry WHERE id = ?",
                LocalDateTime.class,
                entryId
        ));
    }

    @Test
    @DisplayName("我的候补按用户和状态隔离，保留历史并按时间和ID稳定分页")
    void waitlistListShouldFilterUserStatusAndReturnHistory() {
        createConfirmedReservation(0);
        long userId = createExtraUser();
        var old = waitlistService.apply(
                userId,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        waitlistService.cancel(
                userId,
                old.id(),
                "0"
        );
        var failed = waitlistService.apply(
                userId,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        jdbcTemplate.update(
                """
                UPDATE waitlist_entry SET status = 'FAILED', processed_at = ?, failure_reason = '测试失败原因'
                WHERE id = ?
                """,
                LocalDateTime.now(clock),
                failed.id()
        );
        var current = waitlistService.apply(
                userId,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        long otherUser = createExtraUser();
        waitlistService.apply(
                otherUser,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        // 时间相同时按ID排序，活动已取消也不能隐藏用户历史记录
        jdbcTemplate.update(
                "UPDATE waitlist_entry SET joined_at = ? WHERE user_id = ? AND session_id = ?",
                LocalDateTime.now(clock).minusHours(1),
                userId,
                fixture.sessionId()
        );
        jdbcTemplate.update(
                "UPDATE activity SET status = 'CANCELLED' WHERE id = ?",
                fixture.activityId()
        );

        var first = waitlistService.listWaitlists(
                userId,
                new WaitlistQuery(
                        null,
                        1,
                        1
                )
        );
        var second = waitlistService.listWaitlists(
                userId,
                new WaitlistQuery(
                        null,
                        2,
                        1
                )
        );
        var third = waitlistService.listWaitlists(
                userId,
                new WaitlistQuery(
                        null,
                        3,
                        1
                )
        );
        assertEquals(
                3,
                first.total()
        );
        assertEquals(
                3,
                first.totalPages()
        );
        assertEquals(
                current.id(),
                first.records().getFirst().id()
        );
        assertEquals(
                failed.id(),
                second.records().getFirst().id()
        );
        assertEquals(
                old.id(),
                third.records().getFirst().id()
        );
        var row = second.records().getFirst();
        assertEquals(
                WaitlistStatus.FAILED,
                row.status()
        );
        assertEquals(
                "测试失败原因",
                row.failureReason()
        );
        assertNotNull(row.processedAt());
        assertEquals(
                fixture.activityId(),
                row.activityId()
        );
        assertEquals(
                fixture.sessionId(),
                row.sessionId()
        );
        assertEquals(
                fixture.startTime().withNano(0),
                row.startTime().withNano(0)
        );
        assertEquals(
                fixture.endTime().withNano(0),
                row.endTime().withNano(0)
        );
        assertEquals(
                jdbcTemplate.queryForObject(
                        "SELECT title FROM activity WHERE id = ?",
                        String.class,
                        fixture.activityId()
                ),
                row.activityTitle()
        );
        assertEquals(
                jdbcTemplate.queryForObject(
                        "SELECT name FROM venue WHERE id = ?",
                        String.class,
                        fixture.venueId()
                ),
                row.venueName()
        );
        assertEquals(
                1,
                waitlistService.listWaitlists(
                        userId,
                        new WaitlistQuery(
                                WaitlistStatus.WAITING,
                                1,
                                10
                        )
                ).total()
        );
        assertEquals(
                1,
                waitlistService.listWaitlists(
                        otherUser,
                        new WaitlistQuery(
                                null,
                                1,
                                10
                        )
                ).total()
        );
        assertTrue(waitlistService.listWaitlists(
                userId,
                new WaitlistQuery(
                        null,
                        4,
                        1
                )
        ).records().isEmpty());
        assertEquals(
                0,
                waitlistService.listWaitlists(
                        Long.MAX_VALUE,
                        new WaitlistQuery(
                                null,
                                1,
                                10
                        )
                ).total()
        );
    }

    @Test
    @DisplayName("不能取消他人的候补，重复取消不修改容量或处理时间")
    void waitlistCancellationShouldEnforceOwnershipAndKeepCapacity() {
        createConfirmedReservation(0);
        long userId = createExtraUser();
        var entry = waitlistService.apply(
                userId,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        assertEquals(
                ErrorCode.NOT_FOUND,
                assertThrows(
                        BusinessException.class,
                        () -> waitlistService.cancel(
                                fixture.userId(),
                                entry.id(),
                                "0"
                        )
                ).getErrorCode()
        );
        assertEquals(
                1L,
                countWaiting()
        );
        var cancelled = waitlistService.cancel(
                userId,
                entry.id(),
                "0"
        );
        LocalDateTime processedAt = jdbcTemplate.queryForObject(
                "SELECT processed_at FROM waitlist_entry WHERE id = ?",
                LocalDateTime.class,
                entry.id()
        );
        assertNotNull(processedAt);
        assertEquals(
                cancelled.processedAt().withNano(0),
                processedAt.withNano(0)
        );
        assertEquals(
                "CANCELLED",
                jdbcTemplate.queryForObject(
                        "SELECT status FROM waitlist_entry WHERE id = ?",
                        String.class,
                        entry.id()
                )
        );
        assertEquals(
                ErrorCode.CONFLICT,
                assertThrows(
                        BusinessException.class,
                        () -> waitlistService.cancel(
                                userId,
                                entry.id(),
                                "0"
                        )
                ).getErrorCode()
        );
        assertEquals(
                processedAt,
                jdbcTemplate.queryForObject(
                        "SELECT processed_at FROM waitlist_entry WHERE id = ?",
                        LocalDateTime.class,
                        entry.id()
                )
        );
        assertEquals(
                0L,
                countWaiting()
        );
        assertSessionState(
                1,
                0,
                1L
        );
    }

    @Test
    @DisplayName("两个线程同时取消候补时只有一个成功，场次容量保持不变")
    void concurrentWaitlistCancellationShouldSucceedOnlyOnce() throws Exception {
        createConfirmedReservation(0);
        long userId = createExtraUser();
        var entry = waitlistService.apply(
                userId,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> attempt = () -> {
                ready.countDown();
                await(start);
                try {
                    waitlistService.cancel(
                            userId,
                            entry.id(),
                            "0"
                    );
                    return true;
                } catch (BusinessException exception) {
                    assertEquals(
                            ErrorCode.CONFLICT,
                            exception.getErrorCode()
                    );
                    return false;
                }
            };
            Future<Boolean> first = pool.submit(attempt);
            Future<Boolean> second = pool.submit(attempt);
            assertTrue(ready.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));
            start.countDown();
            assertEquals(
                    1,
                    (first.get(
                            WAIT_SECONDS,
                            TimeUnit.SECONDS
                    ) ? 1 : 0)
                    + (second.get(
                            WAIT_SECONDS,
                            TimeUnit.SECONDS
                    ) ? 1 : 0)
            );
            assertEquals(
                    0L,
                    countWaiting()
            );
            assertSessionState(
                    1,
                    0,
                    1L
            );
        } finally {
            start.countDown();
            shutdown(pool);
        }
    }

    @Test
    @DisplayName("取消等锁期间候补已转正，条件更新不会覆盖SUCCESS")
    void cancellationShouldNotOverwriteConcurrentWaitlistSuccess() throws Exception {
        long initialOrder = createConfirmedReservation(0);
        long userId = createExtraUser();
        var entry = waitlistService.apply(
                userId,
                new CreateWaitlistRequest(fixture.sessionId()),
                "0"
        );
        reservationService.cancelReservation(
                fixture.userId(),
                initialOrder,
                "0"
        );
        CountDownLatch promotionLocked = new CountDownLatch(1);
        CountDownLatch allowCommit = new CountDownLatch(1);
        CountDownLatch cancellationStarted = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 仅模拟后续分配器的数据库事务，用于测试取消对并发状态变化的保护
            Future<Long> promotion = pool.submit(() -> transactionTemplate.execute(status -> {
                activityMapper.selectByIdForShare(fixture.activityId());
                activitySessionMapper.selectBySessionIdForUpdate(fixture.sessionId());
                assertEquals(
                        1,
                        activitySessionMapper.decrementRemainingCapacity(
                                fixture.sessionId(),
                                LocalDateTime.now(clock)
                        )
                );
                long orderId = insertAndReturnId(
                        """
                        INSERT INTO reservation_order(user_id, session_id, status, reserved_at)
                        VALUES (?, ?, 'CONFIRMED', ?)
                        """,
                        userId,
                        fixture.sessionId(),
                        LocalDateTime.now(clock)
                );
                jdbcTemplate.update(
                        """
                        UPDATE waitlist_entry SET status = 'SUCCESS',
                            reservation_order_id = ?, processed_at = ? WHERE id = ?
                        """,
                        orderId,
                        LocalDateTime.now(clock),
                        entry.id()
                );
                promotionLocked.countDown();
                await(allowCommit);
                return orderId;
            }));
            assertTrue(promotionLocked.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));
            Future<BusinessException> cancellation = pool.submit(() -> {
                cancellationStarted.countDown();
                return assertThrows(
                        BusinessException.class,
                        () -> waitlistService.cancel(
                                userId,
                                entry.id(),
                                "0"
                        )
                );
            });
            assertTrue(cancellationStarted.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));
            assertThrows(
                    TimeoutException.class,
                    () -> cancellation.get(
                            BLOCK_CHECK_MILLIS,
                            TimeUnit.MILLISECONDS
                    )
            );
            allowCommit.countDown();
            long orderId = promotion.get(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            );
            assertEquals(
                    ErrorCode.CONFLICT,
                    cancellation.get(
                            WAIT_SECONDS,
                            TimeUnit.SECONDS
                    ).getErrorCode()
            );
            assertEquals(
                    "SUCCESS",
                    jdbcTemplate.queryForObject(
                            "SELECT status FROM waitlist_entry WHERE id = ?",
                            String.class,
                            entry.id()
                    )
            );
            assertEquals(
                    orderId,
                    jdbcTemplate.queryForObject(
                            "SELECT reservation_order_id FROM waitlist_entry WHERE id = ?",
                            Long.class,
                            entry.id()
                    )
            );
            assertSessionState(
                    1,
                    0,
                    1L
            );
            // 同时检查SUCCESS记录的订单ID和处理时间在联表结果中正常映射
            var result = waitlistService.listWaitlists(
                    userId,
                    new WaitlistQuery(
                            WaitlistStatus.SUCCESS,
                            1,
                            10
                    )
            );
            assertEquals(
                    orderId,
                    result.records().getFirst().reservationOrderId()
            );
            assertNotNull(result.records().getFirst().processedAt());
        } finally {
            allowCommit.countDown();
            shutdown(pool);
        }
    }

    private long createExtraUser() {
        String suffix = UUID.randomUUID().toString().replace(
                "-",
                ""
        );
        long id = insertAndReturnId(
                """
                INSERT INTO app_user(email, password_hash, display_name, system_role, status)
                VALUES (?, 'integration-test-password', ?, 'USER', 'ENABLED')
                """,
                "waitlist-" + suffix + "@example.com",
                "候补_" + suffix
        );
        extraUserIds.add(id);
        return id;
    }

    @Test
    @DisplayName("管理员先锁定场次时预约等待并按新容量执行")
    void reservationShouldUseUpdatedCapacity_whenAdminLocksSessionFirst()
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch adminLockedSession = new CountDownLatch(1);
        CountDownLatch allowAdminToContinue = new CountDownLatch(1);
        CountDownLatch reservationStarted = new CountDownLatch(1);

        try {
            Future<?> adminFuture = pool.submit(() -> transactionTemplate.execute(status -> {
                activityMapper.selectByIdForShare(fixture.activityId());
                ActivitySession lockedSession = activitySessionMapper
                        .selectByIdForUpdate(
                        fixture.activityId(),
                        fixture.sessionId()
                );
                assertNotNull(lockedSession);
                adminLockedSession.countDown();
                await(allowAdminToContinue);

                activitySessionService.updateSession(
                        fixture.activityId(),
                        fixture.sessionId(),
                        updateRequest(2)
                ,
                        fixture.userId()
                );
                return null;
            }));

            assertTrue(adminLockedSession.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));

            Future<?> reservationFuture = pool.submit(() -> {
                reservationStarted.countDown();
                return reservationService.createReservation(
                        fixture.userId(),
                        new CreateReservationRequest(fixture.sessionId()),
                        "0"
                );
            });

            assertTrue(reservationStarted.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));
            assertThrows(
                    TimeoutException.class,
                    () -> reservationFuture.get(
                            BLOCK_CHECK_MILLIS,
                            TimeUnit.MILLISECONDS
                    )
            );

            allowAdminToContinue.countDown();
            adminFuture.get(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            );
            reservationFuture.get(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            );

            assertSessionState(
                    2,
                    1,
                    1L
            );
        } finally {
            allowAdminToContinue.countDown();
            shutdown(pool);
        }
    }

    @Test
    @DisplayName("预约先锁定场次时管理员等待并在预约提交后拒绝修改")
    void updateShouldSeeReservationAndFail_whenReservationLocksSessionFirst()
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch reservationLockedSession = new CountDownLatch(1);
        CountDownLatch allowReservationToContinue = new CountDownLatch(1);
        CountDownLatch adminStarted = new CountDownLatch(1);

        try {
            Future<?> reservationFuture = pool.submit(() ->
                    transactionTemplate.execute(status -> {
                        activityMapper.selectByIdForShare(fixture.activityId());
                        ActivitySession lockedSession = activitySessionMapper
                                .selectByIdForUpdate(
                                fixture.activityId(),
                                fixture.sessionId()
                        );
                        assertNotNull(lockedSession);
                        reservationLockedSession.countDown();
                        await(allowReservationToContinue);

                        return reservationService.createReservation(
                                fixture.userId(),
                                new CreateReservationRequest(fixture.sessionId()),
                                "0"
                        );
                    })
            );

            assertTrue(reservationLockedSession.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));

            Future<?> adminFuture = pool.submit(() -> {
                adminStarted.countDown();
                return activitySessionService.updateSession(
                        fixture.activityId(),
                        fixture.sessionId(),
                        updateRequest(2)
                ,
                        fixture.userId()
                );
            });

            assertTrue(adminStarted.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));
            assertThrows(
                    TimeoutException.class,
                    () -> adminFuture.get(
                            BLOCK_CHECK_MILLIS,
                            TimeUnit.MILLISECONDS
                    )
            );

            allowReservationToContinue.countDown();
            reservationFuture.get(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            );

            ExecutionException executionException = assertThrows(
                    ExecutionException.class,
                    () -> adminFuture.get(
                            WAIT_SECONDS,
                            TimeUnit.SECONDS
                    )
            );
            BusinessException businessException = assertInstanceOf(
                    BusinessException.class,
                    executionException.getCause()
            );
            assertAll(
                    () -> assertEquals(
                            ErrorCode.CONFLICT,
                            businessException.getErrorCode()
                    ),
                    () -> assertEquals(
                            "场次已有预约或候补，暂不支持调整容量",
                            businessException.getMessage()
                    )
            );

            assertSessionState(
                    1,
                    0,
                    1L
            );
        } finally {
            allowReservationToContinue.countDown();
            shutdown(pool);
        }
    }

    @Test
    @DisplayName("取消预约成功时订单状态和场次名额同时更新")
    void cancellationShouldUpdateOrderAndRestoreCapacity_whenEligible() {
        long orderId = createConfirmedReservation(0);

        ReservationResponse response = reservationService.cancelReservation(
                fixture.userId(),
                orderId,
                "0"
        );

        assertAll(
                () -> assertEquals(
                        orderId,
                        response.id()
                ),
                () -> assertEquals(
                        fixture.sessionId(),
                        response.sessionId()
                ),
                () -> assertEquals(
                        ReservationStatus.CANCELLED,
                        response.status()
                ),
                () -> assertNotNull(response.cancelledAt())
        );
        assertReservationState(
                orderId,
                ReservationStatus.CANCELLED,
                true
        );
        assertSessionState(
                1,
                1,
                0L
        );
    }

    @Test
    @DisplayName("名额恢复失败时订单取消会随事务回滚")
    void cancellationShouldRollbackOrder_whenCapacityRestoreFails() {
        long orderId = createConfirmedReservation(1);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> reservationService.cancelReservation(
                        fixture.userId(),
                        orderId,
                        "0"
                )
        );

        assertAll(
                () -> assertEquals(
                        ErrorCode.CONFLICT,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "场次状态已变化，取消预约失败",
                        exception.getMessage()
                )
        );
        assertReservationState(
                orderId,
                ReservationStatus.CONFIRMED,
                false
        );
        Integer remainingCapacity = jdbcTemplate.queryForObject(
                "SELECT remaining_capacity FROM activity_session WHERE id = ?",
                Integer.class,
                fixture.sessionId()
        );
        assertEquals(
                1,
                remainingCapacity
        );
    }

    @Test
    @DisplayName("两个请求并发取消同一订单时只释放一次名额")
    void concurrentCancellationShouldRestoreCapacityOnlyOnce()
            throws Exception {
        long orderId = createConfirmedReservation(0);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch workersReady = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try {
            Future<Boolean> firstAttempt = pool.submit(() ->
                    attemptCancellation(
                            orderId,
                            workersReady,
                            start
                    ));
            Future<Boolean> secondAttempt = pool.submit(() ->
                    attemptCancellation(
                            orderId,
                            workersReady,
                            start
                    ));

            assertTrue(workersReady.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));
            start.countDown();

            boolean firstSucceeded = firstAttempt.get(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            );
            boolean secondSucceeded = secondAttempt.get(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            );

            long successCount = (firstSucceeded ? 1 : 0)
                    + (secondSucceeded ? 1 : 0);
            assertEquals(
                    1L,
                    successCount
            );
            assertReservationState(
                    orderId,
                    ReservationStatus.CANCELLED,
                    true
            );
            assertSessionState(
                    1,
                    1,
                    0L
            );
        } finally {
            start.countDown();
            shutdown(pool);
        }
    }

    /**
     * 创建仅属于当前测试的用户、分类、场馆、活动和场次
     *
     * @return 测试数据的主键和时间信息
     */
    private TestFixture createFixture() {
        String suffix = UUID.randomUUID().toString();
        // 请求与DATETIME(3)保持相同精度，避免把纳秒差异误判为修改预约窗口
        LocalDateTime now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MILLIS);
        LocalDateTime bookingStartTime = now.minusDays(1);
        LocalDateTime bookingEndTime = now.plusDays(1);
        LocalDateTime startTime = now.plusDays(2);
        LocalDateTime endTime = startTime.plusHours(2);

        long userId = insertAndReturnId(
                """
                INSERT INTO app_user
                    (email, password_hash, display_name, system_role, status)
                VALUES (?, ?, ?, 'USER', 'ENABLED')
                """,
                "it-" + suffix + "@example.com",
                "integration-test-password",
                "并发_" + suffix
        );
        long categoryId = insertAndReturnId(
                """
                INSERT INTO activity_category
                    (name, sort_order, status)
                VALUES (?, 0, 'ENABLED')
                """,
                "并发测试分类-" + suffix
        );
        long venueId = insertAndReturnId(
                """
                INSERT INTO venue
                    (name, city, district, address, contact_phone, status)
                VALUES (?, '测试城市', '测试区', '测试路1号', '10000000000', 'ENABLED')
                """,
                "并发测试场馆-" + suffix
        );
        long activityId = insertAndReturnId(
                """
                INSERT INTO activity
                    (category_id, venue_id, creator_id, title, summary,
                     description, status, published_at)
                VALUES (?, ?, ?, ?, '并发测试活动简介',
                        '仅供并发集成测试使用', 'PUBLISHED', ?)
                """,
                categoryId,
                venueId,
                userId,
                "并发测试活动-" + suffix,
                now
        );
        long sessionId = insertAndReturnId(
                """
                INSERT INTO activity_session
                    (activity_id, start_time, end_time,
                     booking_start_time, booking_end_time,
                     location_detail, capacity, remaining_capacity, status)
                VALUES (?, ?, ?, ?, ?, '并发测试厅', 1, 1, 'SCHEDULED')
                """,
                activityId,
                startTime,
                endTime,
                bookingStartTime,
                bookingEndTime
        );

        return new TestFixture(
                userId,
                categoryId,
                venueId,
                activityId,
                sessionId,
                startTime,
                endTime,
                bookingStartTime,
                bookingEndTime
        );
    }

    /**
     * 构造只调整容量的完整场次修改请求
     *
     * @param capacity 新容量
     * @return 场次修改请求
     */
    private UpdateActivitySessionRequest updateRequest(int capacity) {
        return new UpdateActivitySessionRequest(
                fixture.startTime(),
                fixture.endTime(),
                fixture.bookingStartTime(),
                fixture.bookingEndTime(),
                "并发测试厅",
                capacity,
                "并发变更测试"
        );
    }

    /**
     * 创建一条有效预约并设置对应场次的剩余名额
     *
     * @param remainingCapacity 场次初始剩余名额
     * @return 新预约订单ID
     */
    private long createConfirmedReservation(int remainingCapacity) {
        int updatedRows = jdbcTemplate.update(
                """
                UPDATE activity_session
                SET remaining_capacity = ?
                WHERE id = ?
                """,
                remainingCapacity,
                fixture.sessionId()
        );
        assertEquals(
                1,
                updatedRows
        );

        return insertAndReturnId(
                """
                INSERT INTO reservation_order
                    (user_id, session_id, status, reserved_at)
                VALUES (?, ?, 'CONFIRMED', ?)
                """,
                fixture.userId(),
                fixture.sessionId(),
                LocalDateTime.now(clock).minusMinutes(10)
        );
    }

    /**
     * 等待统一开始信号并尝试取消预约
     *
     * @param orderId 预约订单ID
     * @param workersReady 工作线程就绪信号
     * @param start 统一开始信号
     * @return 当前请求是否取消成功
     */
    private boolean attemptCancellation(
            long orderId,
            CountDownLatch workersReady,
            CountDownLatch start
    ) {
        workersReady.countDown();
        await(start);
        try {
            reservationService.cancelReservation(
                    fixture.userId(),
                    orderId,
                    "0"
            );
            return true;
        } catch (BusinessException exception) {
            assertEquals(
                    ErrorCode.CONFLICT,
                    exception.getErrorCode()
            );
            return false;
        }
    }

    /**
     * 检查预约订单状态和取消时间
     *
     * @param orderId 预约订单ID
     * @param expectedStatus 预期订单状态
     * @param cancelledAtExpected 是否应记录取消时间
     */
    private void assertReservationState(
            long orderId,
            ReservationStatus expectedStatus,
            boolean cancelledAtExpected
    ) {
        String status = jdbcTemplate.queryForObject(
                "SELECT status FROM reservation_order WHERE id = ?",
                String.class,
                orderId
        );
        LocalDateTime cancelledAt = jdbcTemplate.queryForObject(
                "SELECT cancelled_at FROM reservation_order WHERE id = ?",
                LocalDateTime.class,
                orderId
        );

        assertAll(
                () -> assertEquals(
                        expectedStatus.getDatabaseValue(),
                        status
                ),
                () -> assertEquals(
                        cancelledAtExpected,
                        cancelledAt != null
                )
        );
    }

    /**
     * 检查容量、剩余名额和有效预约数量保持一致
     *
     * @param expectedCapacity 预期总容量
     * @param expectedRemainingCapacity 预期剩余名额
     * @param expectedConfirmedCount 预期有效预约数量
     */
    private void assertSessionState(
            int expectedCapacity,
            int expectedRemainingCapacity,
            long expectedConfirmedCount
    ) {
        Integer capacity = jdbcTemplate.queryForObject(
                "SELECT capacity FROM activity_session WHERE id = ?",
                Integer.class,
                fixture.sessionId()
        );
        Integer remainingCapacity = jdbcTemplate.queryForObject(
                "SELECT remaining_capacity FROM activity_session WHERE id = ?",
                Integer.class,
                fixture.sessionId()
        );
        Long confirmedCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM reservation_order
                WHERE session_id = ?
                  AND status = 'CONFIRMED'
                """,
                Long.class,
                fixture.sessionId()
        );

        assertAll(
                () -> assertEquals(
                        expectedCapacity,
                        capacity
                ),
                () -> assertEquals(
                        expectedRemainingCapacity,
                        remainingCapacity
                ),
                () -> assertEquals(
                        expectedConfirmedCount,
                        confirmedCount
                ),
                () -> assertEquals(
                        capacity - confirmedCount.intValue(),
                        remainingCapacity
                )
        );
    }

    /**
     * 执行插入并返回数据库生成的主键
     *
     * @param sql 插入SQL
     * @param parameters SQL参数
     * @return 数据库生成的主键
     */
    private long insertAndReturnId(
            String sql,
            Object... parameters
    ) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(
                connection -> {
            PreparedStatement statement = connection.prepareStatement(
                        sql,
                        Statement.RETURN_GENERATED_KEYS
                );
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(
                        index + 1,
                        parameters[index]
                );
            }
            return statement;
        },
                keyHolder
        );

        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("测试数据插入后未返回主键");
        }
        return key.longValue();
    }

    /**
     * 等待并发测试信号
     *
     * @param latch 需要等待的信号
     */
    private void await(CountDownLatch latch) {
        try {
            if (!latch.await(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            )) {
                throw new IllegalStateException("等待并发测试信号超时");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "等待并发测试信号时线程被中断",
                    exception
            );
        }
    }

    /**
     * 关闭测试线程池
     *
     * @param pool 测试线程池
     */
    private void shutdown(ExecutorService pool) {
        pool.shutdownNow();
        try {
            assertTrue(pool.awaitTermination(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            ));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "关闭并发测试线程池时线程被中断",
                    exception
            );
        }
    }

    /**
     * 当前测试创建的数据主键和场次时间
     */
    private record TestFixture(
            long userId,
            long categoryId,
            long venueId,
            long activityId,
            long sessionId,
            LocalDateTime startTime,
            LocalDateTime endTime,
            LocalDateTime bookingStartTime,
            LocalDateTime bookingEndTime) {
    }
}
