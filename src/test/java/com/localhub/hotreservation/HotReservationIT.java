package com.localhub.hotreservation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.localhub.LocalHubApplication;
import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.common.exception.BusinessException;
import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.*;
import com.localhub.hotreservation.dto.*;
import com.localhub.hotreservation.mapper.HotReservationMapper;
import com.localhub.hotreservation.messaging.RabbitHotCommandLog;
import com.localhub.hotreservation.service.*;
import com.localhub.hotreservation.service.impl.HotPublishQueueCacheImpl;
import com.localhub.hotreservation.service.impl.HotReservationServiceImpl;
import com.localhub.hotreservation.service.impl.HotSessionStateCacheImpl;
import com.localhub.outbox.service.OutboxEventProcessingService;
import com.localhub.reservation.dto.CreateReservationRequest;
import com.localhub.reservation.service.ReservationService;
import com.localhub.user.domain.SystemRole;
import com.localhub.waitlist.service.WaitlistAllocationService;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.Statement;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** 仅使用明确命名的隔离种子副本、三节点 Redis Cluster 和三副本 RabbitMQ Stream。 */
@ActiveProfiles("local")
@EnabledIfSystemProperty(
        named = "localhub.benchmark.schema",
        matches = "localhub_bench_[0-9a-f]{12}")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "localhub.hot-reservation.enabled=true",
            "localhub.hot-reservation.initial-delay-ms=3600000",
            "localhub.hot-reservation.stream-host=127.0.0.1",
            "localhub.hot-reservation.stream-port=15552",
            "localhub.hot-reservation.stream-nodes=127.0.0.1:15552,127.0.0.1:15553,127.0.0.1:15554",
            "spring.rabbitmq.username=hot_test",
            "spring.rabbitmq.password=localhub-hot-it-only",
            "localhub.waitlist.maintenance.enabled=false",
            "localhub.waitlist.allocation.enabled=false",
            "localhub.outbox.processing.enabled=false",
            "localhub.outbox.publication.enabled=false",
            "localhub.messaging.rabbitmq.enabled=false",
            "localhub.activity.detail-warmup.enabled=false",
            "spring.data.redis.cluster.nodes=127.0.0.1:7401,127.0.0.1:7402,127.0.0.1:7403"
        })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HotReservationIT {
    static final long SEED_AUTH_VERSION = 0L;
    static final String SCHEMA = System.getProperty("localhub.benchmark.schema");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> "jdbc:mysql://127.0.0.1:3306/" + SCHEMA);
        r.add("localhub.hot-reservation.stream-prefix", () -> SCHEMA + ".hot.");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;
    @Autowired Environment environment;
    @Autowired HotReservationProperties config;
    @Autowired HotSessionLifecycleService lifecycle;
    @Autowired HotSessionMaintenanceService maintenance;
    @Autowired HotSessionDiagnosticsService diagnostics;
    @Autowired HotReservationService service;
    @Autowired HotSessionStateCache stateCache;
    @Autowired HotAdmissionCache admissionCache;
    @Autowired HotPublishQueueCache publishQueue;
    @Autowired HotReservationMapper mapper;
    @MockitoSpyBean HotReservationProcessor processor;
    @MockitoSpyBean RabbitHotCommandLog firstLog;
    @Autowired StringRedisTemplate redis;
    @Autowired ReservationService ordinary;
    @Autowired WaitlistAllocationService oldAllocator;
    @Autowired OutboxEventProcessingService notificationProcessor;
    @Autowired JwtTokenIssuer jwtIssuer;

    @Test
    @Order(1)
    void admissionAndProjection_shouldNotDoubleDeductOrResetAcrossInstances() throws Exception {
        long id = session(100);
        List<Long> users = users(110);
        // 真实 Cluster 上验证原子预占，不依赖后台消费速度。
        long now = clock.millis();
        stateCache.initialize(id, 1, 100, 0, now - 10000, now + 60000, now + 120000, -1);
        List<HotCommand> admitted = Collections.synchronizedList(new ArrayList<>());
        try (var pool = Executors.newFixedThreadPool(32)) {
            List<Future<?>> work = new ArrayList<>();
            for (long user : users)
                work.add(
                        pool.submit(
                                () -> {
                                    try {
                                        admitted.add(
                                                admissionCache.admit(
                                                        id,
                                                        user,
                                                        SEED_AUTH_VERSION,
                                                        request(HotCommand.Kind.RESERVE, null), true, 1).command());
                                    } catch (BusinessException full) {
                                        assertTrue(full.getMessage().contains("FULL"));
                                    }
                                }));
            for (var f : work) f.get(15, TimeUnit.SECONDS);
        }
        assertEquals(100, admitted.size());
        assertEquals("100", field(id, "pendingCount"));
        stateCache.initialize(id, 1, 100, 0, now - 10000, now + 60000, now + 120000, -1);
        assertEquals("100", field(id, "pendingCount"));
        HotCommand a = admitted.getFirst(), b = admitted.get(1);
        HotResult newer =
                new HotResult(
                        id,
                        b.requestId(),
                        b.userId(),
                        "RESERVE",
                        null,
                        1,
                        2,
                        "SUCCEEDED",
                        null,
                        2L,
                        98,
                        0);
        HotResult older =
                new HotResult(
                        id,
                        a.requestId(),
                        a.userId(),
                        "RESERVE",
                        null,
                        1,
                        1,
                        "SUCCEEDED",
                        null,
                        1L,
                        99,
                        0);
        stateCache.settle(newer);
        stateCache.settle(older);
        stateCache.settle(older);
        assertEquals("98", field(id, "dbRemaining"));
        assertEquals("98", field(id, "pendingCount"));
        assertEquals(HotAdmissionCache.AdmissionStatus.SETTLED, admissionCache.admit(
                id, a.userId(), SEED_AUTH_VERSION, new HotCommandRequest(a.requestId(), a.type(), null), true, 1).status());
        assertNull(admissionCache.command(id, a.requestId()));
        publishQueue.markAccepted(a);
        assertFalse(admissionCache.accepted(id, a.requestId()));
        stateCache.remove(id);
    }

    @Test
    @Order(2)
    void orderedCommands_shouldPreserveReservationThenWaitlistAndAllocateCancellation()
            throws Exception {
        long id = session(1);
        List<Long> users = users(3);
        lifecycle.warmup(id);
        HotCommandRequest a = request(HotCommand.Kind.RESERVE, null);
        assertEquals("ACCEPTED", service.submit(id, users.get(0), SEED_AUTH_VERSION, a).status());
        HotCommandRequest b = request(HotCommand.Kind.JOIN_WAITLIST, null);
        assertEquals("ACCEPTED", service.submit(id, users.get(1), SEED_AUTH_VERSION, b).status());
        HotResult booked = awaitResult(id, a.requestId());
        HotResult waiting = awaitResult(id, b.requestId());
        assertEquals("SUCCEEDED", booked.status());
        assertEquals("SUCCEEDED", waiting.status());
        assertTrue(booked.streamOffset() < waiting.streamOffset());
        assertEquals(
                1,
                count(
                        "SELECT COUNT(*) FROM waitlist_entry WHERE session_id=? AND"
                                + " status='WAITING'",
                        id));
        assertThrows(
                BusinessException.class,
                () -> ordinary.createReservation(users.get(2), new CreateReservationRequest(id), "0"));
        assertFalse(oldAllocator.allocateOne(id));
        HotCommandRequest cancel = request(HotCommand.Kind.CANCEL_RESERVATION, booked.businessId());
        assertEquals("ACCEPTED", service.submit(id, users.get(0), SEED_AUTH_VERSION, cancel).status());
        assertEquals("SUCCEEDED", awaitResult(id, cancel.requestId()).status());
        assertEquals(0, count("SELECT remaining_capacity FROM activity_session WHERE id=?", id));
        assertEquals(
                0,
                count(
                        "SELECT COUNT(*) FROM waitlist_entry WHERE session_id=? AND"
                                + " status='WAITING'",
                        id));
        assertEquals(
                1,
                count(
                        "SELECT COUNT(*) FROM reservation_order WHERE session_id=? AND user_id="
                                + users.get(1)
                                + " AND status='CONFIRMED'",
                        id));
        assertEquals("SUCCEEDED", service.submit(id, users.get(0), SEED_AUTH_VERSION, cancel).status());
        assertThrows(BusinessException.class, () -> service.submit(id, users.get(2), SEED_AUTH_VERSION, cancel));
        assertThrows(
                BusinessException.class, () -> service.query(id, users.get(2), cancel.requestId()));
        maintenance.tick();
        assertEquals("0", field(id, "pendingCount"));
        List<String> events =
                jdbc.queryForList(
                        "SELECT id FROM outbox_event WHERE dedup_key=? OR dedup_key=?",
                        String.class,
                        "RESERVATION_CONFIRMED:" + booked.businessId(),
                        "WAITLIST_SUCCESS:" + waiting.businessId());
        assertEquals(2, events.size());
        for (String event : events) {
            var claim = notificationProcessor.claim(event);
            assertNotNull(claim);
            assertTrue(notificationProcessor.processOne(claim));
            assertNull(notificationProcessor.claim(event));
        }
    }

    @Test
    @Order(3)
    void changedAccountShouldRejectQueuedCommandAndSettleTheReservationOnce() throws Exception {
        long id = session(1);
        String email = "hot-auth-" + UUID.randomUUID() + "@example.com";
        jdbc.update("INSERT INTO app_user(email, display_name, password_hash) VALUES(?,?,?)",
                email, email, "test-fixture");
        long user = jdbc.queryForObject("SELECT id FROM app_user WHERE email=?", Long.class, email);
        lifecycle.warmup(id);
        var request = request(HotCommand.Kind.RESERVE, null);

        // 第一次请求已经预占但尚未发布；用户改密后用新令牌重试同一申请号。
        doReturn(false).doCallRealMethod().when(firstLog).publish(
                argThat(command -> command != null && command.requestId().equals(request.requestId())));
        assertEquals("UNKNOWN", service.submit(id, user, SEED_AUTH_VERSION, request).status());
        jdbc.update("UPDATE app_user SET password_hash=? WHERE id=?", UUID.randomUUID().toString(), user);
        long newVersion = jdbc.queryForObject("SELECT auth_version FROM app_user WHERE id=?", Long.class, user);
        assertEquals(SEED_AUTH_VERSION + 1, newVersion);
        assertEquals("UNKNOWN", service.submit(id, user, newVersion, request).status());
        awaitMaintenance(() -> {
            maintenance.tick();
            return mapper.selectResult(id, request.requestId()) != null;
        }, 10000);

        HotResult failed = awaitResult(id, request.requestId());
        assertEquals("FAILED", failed.status());
        assertTrue(failed.reason().contains("账号状态已变化"));
        assertNull(failed.businessId());
        assertEquals(0, count("SELECT COUNT(*) FROM reservation_order WHERE session_id=?", id));
        assertEquals(1, count("SELECT remaining_capacity FROM activity_session WHERE id=?", id));
        maintenance.tick();
        assertTrue(stateCache.settle(failed));
        assertTrue(stateCache.settle(failed));
        assertEquals("0", field(id, "pendingCount"));
        assertEquals("1", field(id, "dbRemaining"));

        var fresh = request(HotCommand.Kind.RESERVE, null);
        assertEquals("ACCEPTED", service.submit(id, user, newVersion, fresh).status());
        assertEquals("SUCCEEDED", awaitResult(id, fresh.requestId()).status());
    }

    @Test
    @Order(3)
    void processor_shouldRecoverUnknownCommitAndHonorAdmissionDeadlineAndFence() {
        long id = session(2);
        mapper.initializeState(id);
        mapper.updatePhase(id, "READY");
        long user = users(1).getFirst();
        HotState claim = processor.claim(id);
        long now = clock.millis();
        // 后台处理时已过报名截止，但登记和入队都在有效期内。
        jdbc.update(
                "UPDATE activity_session SET booking_end_time=? WHERE id=?",
                LocalDateTime.now(clock).minusSeconds(1),
                id);
        HotCommand command =
                new HotCommand(
                        id,
                        UUID.randomUUID().toString(),
                        user,
                        SEED_AUTH_VERSION,
                        HotCommand.Kind.RESERVE,
                        null,
                        1,
                        now - 3000,
                        now + 2000);
        processor.process(command, 0, now - 2000, claim.consumerFence());
        assertEquals("SUCCEEDED", mapper.selectResult(id, command.requestId()).status());
        processor.process(command, 1, now - 2000, claim.consumerFence());
        assertEquals(1, count("SELECT remaining_capacity FROM activity_session WHERE id=?", id));
        long second = users(2).get(1);
        HotCommand expired =
                new HotCommand(
                        id,
                        UUID.randomUUID().toString(),
                        second,
                        SEED_AUTH_VERSION,
                        HotCommand.Kind.RESERVE,
                        null,
                        1,
                        now - 5000,
                        now - 3000);
        processor.process(expired, 2, now - 1000, claim.consumerFence());
        assertEquals("FAILED", mapper.selectResult(id, expired.requestId()).status());
        // 旧格式持久日志缺少账号版本，不能把它按账号初始版本 0 执行。
        var json = JsonMapper.builder().build();
        var legacyJson = json.valueToTree(command).deepCopy();
        ((tools.jackson.databind.node.ObjectNode) legacyJson).remove("authVersion");
        ((tools.jackson.databind.node.ObjectNode) legacyJson).put("requestId", UUID.randomUUID().toString());
        var legacy = json.treeToValue(legacyJson, HotCommand.class);
        processor.process(legacy, 3, now - 2000, claim.consumerFence());
        var failed = mapper.selectResult(id, legacy.requestId());
        assertEquals("FAILED", failed.status());
        assertTrue(failed.reason().contains("账号状态已变化"));
        assertEquals(1, count("SELECT remaining_capacity FROM activity_session WHERE id=?", id));
        HotState replacement = processor.claim(id);
        assertThrows(
                IllegalStateException.class,
                () -> processor.process(expired, 3, now, claim.consumerFence()));
        assertTrue(replacement.consumerFence() > claim.consumerFence());
    }

    @Test
    @Order(4)
    void missingRedis_shouldDrainBeforeRebuildAndNeverReissueConsumedQuota() throws Exception {
        long id = session(2);
        lifecycle.warmup(id);
        long user = users(1).getFirst();
        var request = request(HotCommand.Kind.RESERVE, null);
        service.submit(id, user, SEED_AUTH_VERSION, request);
        assertEquals("SUCCEEDED", awaitResult(id, request.requestId()).status());
        stateCache.remove(id);
        maintenance.tick();
        assertEquals(HotSessionPhase.RECOVERY_DRAINING, mapper.selectState(id).phase());
        await(
                () -> {
                    maintenance.tick();
                    return mapper.selectState(id).generation() == 2;
                },
                20000);
        assertEquals("1", field(id, "dbRemaining"));
        assertEquals("0", field(id, "pendingCount"));
        assertEquals("SUCCEEDED", service.submit(id, user, SEED_AUTH_VERSION, request).status());
        assertEquals(1, count("SELECT remaining_capacity FROM activity_session WHERE id=?", id));
        lifecycle.pause(id);
        await(
                () -> {
                    maintenance.tick();
                    return mapper.selectState(id).phase() == HotSessionPhase.PAUSED;
                },
                20000);
        assertFalse(
                jdbc.queryForObject(
                        "SELECT COUNT(*)>0 FROM hot_session_control WHERE session_id=? AND phase <>"
                                + " 'PAUSED'",
                        Boolean.class,
                        id));
        lifecycle.resume(id);
        assertEquals(3, mapper.selectState(id).generation());
    }

    @Test
    @Order(5)
    void databaseFailure_shouldKeepHeadAndPreventLaterWaitlistFromOvertaking() throws Exception {
        long id = session(1);
        lifecycle.warmup(id);
        List<Long> users = users(2);
        var first = request(HotCommand.Kind.RESERVE, null);
        var second = request(HotCommand.Kind.JOIN_WAITLIST, null);
        AtomicBoolean unavailable = new AtomicBoolean(true);
        CountDownLatch attempted = new CountDownLatch(1);
        doAnswer(
                        call -> {
                            HotCommand c = call.getArgument(0);
                            if (c.requestId().equals(first.requestId()) && unavailable.get()) {
                                attempted.countDown();
                                throw new TransientDataAccessResourceException("模拟数据库暂时不可用");
                            }
                            return call.callRealMethod();
                        })
                .when(processor)
                .process(any(), anyLong(), anyLong(), anyLong());
        try {
            assertEquals("ACCEPTED", service.submit(id, users.get(0), SEED_AUTH_VERSION, first).status());
            assertTrue(attempted.await(5, TimeUnit.SECONDS));
            assertEquals("ACCEPTED", service.submit(id, users.get(1), SEED_AUTH_VERSION, second).status());
            assertNull(mapper.selectResult(id, second.requestId()));
        } finally {
            unavailable.set(false);
        }
        assertEquals("SUCCEEDED", awaitResult(id, first.requestId()).status());
        assertEquals("SUCCEEDED", awaitResult(id, second.requestId()).status());
        assertEquals(0, count("SELECT remaining_capacity FROM activity_session WHERE id=?", id));
    }

    @Test
    @Order(5)
    void diagnostics_shouldFollowRequestAcrossPublishStreamAndRedisSync() throws Exception {
        long id = session(2);
        lifecycle.warmup(id);
        long user = users(1).getFirst();
        var request = request(HotCommand.Kind.RESERVE, null);
        String requestId = request.requestId();
        AtomicBoolean confirm = new AtomicBoolean(false);
        AtomicBoolean consume = new AtomicBoolean(false);
        doAnswer(call -> confirm.get() ? call.callRealMethod() : false)
                .when(firstLog).publish(argThat(command -> command != null && requestId.equals(command.requestId())));
        doAnswer(call -> {
            HotCommand command = call.getArgument(0);
            if (requestId.equals(command.requestId()) && !consume.get()) {
                throw new TransientDataAccessResourceException("模拟热点落库暂不可用");
            }
            return call.callRealMethod();
        }).when(processor).process(any(), anyLong(), anyLong(), anyLong());

        try {
            assertEquals("UNKNOWN", service.submit(id, user, SEED_AUTH_VERSION, request).status());
            var publishing = diagnostics.publishBacklog(id, requestId);
            assertEquals(1L, publishing.pendingCount());
            assertEquals(requestId, publishing.oldestPendingRequestId());
            assertNotNull(publishing.oldestPendingAgeMs());
            assertEquals("PUBLISH_UNCONFIRMED", publishing.request().stage());

            confirm.set(true);
            assertEquals("UNKNOWN", service.submit(id, user, SEED_AUTH_VERSION, request).status());
            await(() -> {
                maintenance.tick();
                var head = diagnostics.publishBacklog(id).stream().localHead();
                return head != null && requestId.equals(head.requestId()) && head.lastFailedAt() != null;
            }, 8000);
            var processing = diagnostics.publishBacklog(id, requestId);
            assertEquals(0L, processing.pendingCount());
            assertTrue(processing.stream().offsetLag() > 0);
            assertNotNull(processing.stream().oldestObservedAgeMs());
            assertEquals(requestId, processing.stream().localHead().requestId());
            assertEquals("STREAM_PENDING", processing.request().stage());
        } finally {
            confirm.set(true);
            consume.set(true);
        }

        assertEquals("SUCCEEDED", awaitResult(id, requestId).status());
        var syncing = diagnostics.publishBacklog(id, requestId);
        assertEquals(0L, syncing.stream().offsetLag());
        assertEquals(1L, syncing.redisSync().pendingCount());
        assertEquals(requestId, syncing.redisSync().oldestRequestId());
        assertNotNull(syncing.redisSync().oldestAgeMs());
        assertEquals("REDIS_SYNC_PENDING", syncing.request().stage());

        maintenance.tick();
        var completed = diagnostics.publishBacklog(id, requestId);
        assertEquals(0L, completed.redisSync().pendingCount());
        assertEquals("COMPLETED", completed.request().stage());
    }

    @Test
    @Order(5)
    void slowFirstPublishDoesNotRaceWithMaintenanceOrSameIdSubmission() throws Exception {
        long id = session(2);
        lifecycle.warmup(id);
        long user = users(1).getFirst();
        var request = request(HotCommand.Kind.RESERVE, null);
        var publishing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        doAnswer(call -> {
            if (calls.incrementAndGet() == 1) {
                publishing.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
            }
            return call.callRealMethod();
        }).when(firstLog).publish(argThat(command -> command != null && request.requestId().equals(command.requestId())));

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var original = executor.submit(() -> service.submit(id, user, SEED_AUTH_VERSION, request));
            try {
                assertTrue(publishing.await(3, TimeUnit.SECONDS));
                maintenance.tick();
                assertEquals("UNKNOWN", service.submit(id, user, SEED_AUTH_VERSION, request).status());
                var pending = diagnostics.publishBacklog(id);
                assertEquals(1, calls.get());
                assertEquals(1L, pending.pendingCount());
                assertEquals(0L, pending.dueRetryCount());
                assertEquals(0L, pending.oldestPendingRetryAttempts());
            } finally {
                release.countDown();
            }
            assertEquals("ACCEPTED", original.get(5, TimeUnit.SECONDS).status());
        }
        assertEquals("SUCCEEDED", awaitResult(id, request.requestId()).status());
    }

    @Test
    @Order(5)
    void staleDatabaseMissCannotReadmitSettledRequestAcrossGenerations() throws Exception {
        for (boolean switchGeneration : List.of(false, true)) {
            long id = session(2);
            lifecycle.warmup(id);
            long user = users(1).getFirst();
            var request = request(HotCommand.Kind.RESERVE, null);
            var staleRead = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var delayFirstRead = new AtomicBoolean(true);
            var delayingMapper = mock(HotReservationMapper.class, org.mockito.AdditionalAnswers.delegatesTo(mapper));
            doAnswer(invocation -> {
                HotResult result = mapper.selectResult(id, request.requestId());
                if (delayFirstRead.getAndSet(false)) {
                    assertNull(result);
                    staleRead.countDown();
                    assertTrue(resume.await(15, TimeUnit.SECONDS));
                }
                return result;
            }).when(delayingMapper).selectResult(id, request.requestId());
            HotReservationService delayed = new HotReservationServiceImpl(config, admissionCache, publishQueue, delayingMapper, firstLog);
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var retry = executor.submit(() -> delayed.submit(id, user, SEED_AUTH_VERSION, request));
                try {
                    assertTrue(staleRead.await(3, TimeUnit.SECONDS));
                    assertEquals("ACCEPTED", service.submit(id, user, SEED_AUTH_VERSION, request).status());
                    assertEquals("SUCCEEDED", awaitResult(id, request.requestId()).status());
                    maintenance.tick();
                    assertEquals("0", field(id, "pendingCount"));
                    if (switchGeneration) {
                        lifecycle.pause(id);
                        awaitMaintenance(() -> {
                            maintenance.tick();
                            return mapper.selectState(id).phase() == HotSessionPhase.PAUSED;
                        }, 15000);
                        lifecycle.resume(id);
                        assertEquals(2, mapper.selectState(id).generation());
                    }
                } finally {
                    resume.countDown();
                }
                assertEquals("SUCCEEDED", retry.get(5, TimeUnit.SECONDS).status());
            }
            assertEquals("0", field(id, "pendingCount"));
            assertEquals(0L, diagnostics.publishBacklog(id).pendingCount());
            assertEquals(1, count("SELECT COUNT(*) FROM reservation_order WHERE session_id=?", id));
        }
    }

    @Test
    @Order(5)
    void corruptStreamRecordsAdvanceAndAssociatedReservationSettles() throws Exception {
        long id = session(2);
        lifecycle.warmup(id);
        List<Long> users = users(2);
        var request = request(HotCommand.Kind.RESERVE, null);
        var admitted = admissionCache.admit(id, users.getFirst(), SEED_AUTH_VERSION, request, true, 1).command();
        try (var stream = com.rabbitmq.stream.Environment.builder().host("127.0.0.1")
                .port(15552).username("hot_test").password("localhub-hot-it-only").build();
             var producer = stream.producerBuilder().stream(SCHEMA + ".hot." + id).build()) {
            publishMalformed(producer, null);
            publishMalformed(producer, admitted);
            publishQueue.markAccepted(admitted);
            var next = request(HotCommand.Kind.RESERVE, null);
            assertEquals("ACCEPTED", service.submit(id, users.get(1), SEED_AUTH_VERSION, next).status());
            var failed = awaitResult(id, request.requestId());
            var succeeded = awaitResult(id, next.requestId());
            assertEquals("FAILED", failed.status());
            assertTrue(failed.reason().contains("损坏"));
            assertTrue(failed.streamOffset() < succeeded.streamOffset());
            assertEquals("SUCCEEDED", succeeded.status());
            assertEquals(succeeded.streamOffset(), mapper.selectState(id).processedOffset());
            maintenance.tick();
            assertEquals("0", field(id, "pendingCount"));
            assertEquals(1, count("SELECT COUNT(*) FROM reservation_order WHERE session_id=?", id));
        }
    }

    private void publishMalformed(com.rabbitmq.stream.Producer producer, HotCommand command) throws Exception {
        var builder = producer.messageBuilder();
        if (command != null) builder.applicationProperties()
                .entry("requestId", command.requestId())
                .entry("generation", command.generation())
                .entry("type", command.type().name());
        var confirmed = new CompletableFuture<Boolean>();
        producer.send(builder.addData("{".getBytes(StandardCharsets.UTF_8)).build(),
                status -> confirmed.complete(status.isConfirmed()));
        assertTrue(confirmed.get(5, TimeUnit.SECONDS));
    }

    @Test
    @Order(5)
    void waitlistJoinRequiresQueueOrFullCapacityAndExitWorksAfterStart() throws Exception {
        long id = session(2);
        lifecycle.warmup(id);
        List<Long> users = users(2);
        var premature = request(HotCommand.Kind.JOIN_WAITLIST, null);
        assertEquals("ACCEPTED", service.submit(id, users.get(0), SEED_AUTH_VERSION, premature).status());
        var rejected = awaitResult(id, premature.requestId());
        assertEquals("FAILED", rejected.status());
        assertEquals("当前仍有剩余名额，请直接预约", rejected.reason());
        assertEquals(0, count("SELECT COUNT(*) FROM waitlist_entry WHERE session_id=?", id));

        jdbc.update("INSERT INTO waitlist_entry(user_id,session_id,status) VALUES (?,?,'WAITING')", users.get(0), id);
        jdbc.update("INSERT INTO waitlist_entry(user_id,session_id,status) VALUES (?,?,'WAITING')", users.get(1), id);
        long target = jdbc.queryForObject("SELECT id FROM waitlist_entry WHERE session_id=? AND user_id=?",
                Long.class, id, users.get(0));
        LocalDateTime now = LocalDateTime.now(clock);
        jdbc.update("""
                UPDATE activity_session SET booking_end_time=?, start_time=? WHERE id=?
                """, now.minusMinutes(2), now.minusMinutes(1), id);
        String stateKey = HotSessionStateCacheImpl.stateKey(id);
        redis.opsForHash().put(stateKey, "bookingEnd", Long.toString(clock.millis() - 120000));
        redis.opsForHash().put(stateKey, "startTime", Long.toString(clock.millis() - 60000));
        var exit = request(HotCommand.Kind.LEAVE_WAITLIST, target);
        assertEquals("ACCEPTED", service.submit(id, users.get(0), SEED_AUTH_VERSION, exit).status());
        assertEquals(target, awaitResult(id, exit.requestId()).businessId());
        assertEquals("CANCELLED", jdbc.queryForObject("SELECT status FROM waitlist_entry WHERE id=?", String.class, target));
        assertEquals(1, count("SELECT COUNT(*) FROM waitlist_entry WHERE session_id=? AND status='WAITING'", id));
        assertEquals(0, count("SELECT COUNT(*) FROM reservation_order WHERE session_id=?", id));
    }

    @Test
    @Order(5)
    void maintenanceClaimsAreSharedByRedisInstancesAndPausedGenerationCannotClaim() throws Exception {
        long id = session(2);
        lifecycle.warmup(id);
        HotSessionStateCache secondStateCache = new HotSessionStateCacheImpl(redis);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> stateCache.claimMaintain(id, 1));
            var second = executor.submit(() -> secondStateCache.claimMaintain(id, 1));
            var firstBucket = first.get(5, TimeUnit.SECONDS);
            var secondBucket = second.get(5, TimeUnit.SECONDS);
            assertTrue(firstBucket != null || secondBucket != null);
            if (firstBucket != null && secondBucket != null) assertNotEquals(firstBucket, secondBucket);
        }
        assertNull(stateCache.claimMaintain(id, 2));
        lifecycle.pause(id);
        assertNull(secondStateCache.claimMaintain(id, 1));
    }

    @Test
    @Order(5)
    void capacityReleaseFailureRollsBackOrderAndConsumerPosition() {
        long id = session(2);
        long user = users(1).getFirst();
        mapper.initializeState(id);
        mapper.updatePhase(id, "READY");
        jdbc.update("INSERT INTO reservation_order(user_id,session_id,status) VALUES (?,?,'CONFIRMED')", user, id);
        long order = jdbc.queryForObject("SELECT id FROM reservation_order WHERE user_id=? AND session_id=?",
                Long.class, user, id);
        var claim = processor.claim(id);
        long now = clock.millis();
        var command = new HotCommand(id, UUID.randomUUID().toString(), user, SEED_AUTH_VERSION,
                HotCommand.Kind.CANCEL_RESERVATION, order, 1, now, now + 5000);

        assertThrows(IllegalStateException.class, () -> processor.process(command, 0, now, claim.consumerFence()));
        assertEquals("CONFIRMED", jdbc.queryForObject("SELECT status FROM reservation_order WHERE id=?", String.class, order));
        assertEquals(2, count("SELECT remaining_capacity FROM activity_session WHERE id=?", id));
        assertEquals(-1, mapper.selectState(id).processedOffset());
        assertNull(mapper.selectResult(id, command.requestId()));
    }

    @Test
    @Order(6)
    void seededHotspots_shouldCompareAdmissionAndCompletionAndPreserveTwoThousandWaiters()
            throws Exception {
        assertEquals(
                100, count("SELECT remaining_capacity FROM activity_session WHERE id=?", 5371));
        assertEquals(
                2000,
                count(
                        "SELECT COUNT(*) FROM waitlist_entry WHERE status='WAITING' AND"
                                + " session_id=?",
                        5375));
        List<Long> contenders =
                jdbc.queryForList(
                        """
SELECT u.id FROM app_user u WHERE u.status='ENABLED' AND u.auth_version=0 AND NOT EXISTS
(SELECT 1 FROM reservation_order r WHERE r.user_id=u.id AND r.session_id=5371 AND r.status='CONFIRMED')
ORDER BY u.id LIMIT 500
""",
                        Long.class);
        long baseline = session(100);
        List<Long> baselineMs = Collections.synchronizedList(new ArrayList<>());
        long baselineStart = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(32)) {
            List<Future<?>> jobs = new ArrayList<>();
            for (long user : contenders)
                jobs.add(
                        pool.submit(
                                () -> {
                                    long start = System.nanoTime();
                                    try {
                                        ordinary.createReservation(
                                                user, new CreateReservationRequest(baseline),
                                                "0");
                                    } catch (BusinessException full) {
                                    }
                                    baselineMs.add(
                                            TimeUnit.NANOSECONDS.toMillis(
                                                    System.nanoTime() - start));
                                }));
            for (var job : jobs) job.get(30, TimeUnit.SECONDS);
        }
        long baselineTotal = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - baselineStart);
        assertEquals(
                100,
                count(
                        "SELECT COUNT(*) FROM reservation_order WHERE status='CONFIRMED' AND"
                                + " session_id=?",
                        baseline));
        lifecycle.warmup(5371);
        lifecycle.warmup(5375);
        List<Long> admissionMs = Collections.synchronizedList(new ArrayList<>());
        List<String> accepted = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger lockWaitPeak = new AtomicInteger();
        try (var monitor = Executors.newSingleThreadScheduledExecutor();
                var pool = Executors.newFixedThreadPool(32)) {
            monitor.scheduleAtFixedRate(
                    () -> {
                        Integer n =
                                jdbc.queryForObject(
                                        """
SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits w
JOIN performance_schema.data_locks l ON l.ENGINE=w.ENGINE AND l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
WHERE l.OBJECT_SCHEMA=? AND l.OBJECT_NAME='activity_session'
""",
                                        Integer.class,
                                        SCHEMA);
                        lockWaitPeak.accumulateAndGet(n, Math::max);
                    },
                    0,
                    20,
                    TimeUnit.MILLISECONDS);
            long started = System.nanoTime();
            List<Future<?>> jobs = new ArrayList<>();
            for (long user : contenders)
                jobs.add(
                        pool.submit(
                                () -> {
                                    var request = request(HotCommand.Kind.RESERVE, null);
                                    long start = System.nanoTime();
                                    try {
                                        var response = service.submit(5371, user, SEED_AUTH_VERSION, request);
                                        if (response.status().equals("ACCEPTED"))
                                            accepted.add(request.requestId());
                                        else fail("集成环境出现未确认发布：" + response.status());
                                    } catch (BusinessException full) {
                                        assertTrue(full.getMessage().contains("FULL"));
                                    }
                                    admissionMs.add(
                                            TimeUnit.NANOSECONDS.toMillis(
                                                    System.nanoTime() - start));
                                }));
            for (var job : jobs) job.get(30, TimeUnit.SECONDS);
            long admissionTotal = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            for (String request : accepted)
                assertEquals("SUCCEEDED", awaitResult(5371, request).status());
            long completionTotal = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertEquals(100, accepted.size());
            assertEquals(
                    0, count("SELECT remaining_capacity FROM activity_session WHERE id=?", 5371));
            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("scope", "Service调用，500用户，32并发，单次本地运行；非HTTP延迟，非生产结论");
            metrics.put("baselineTotalMs", baselineTotal);
            metrics.put("baselineP95Ms", p95(baselineMs));
            metrics.put("hotAdmissionTotalMs", admissionTotal);
            metrics.put("hotAdmissionP95Ms", p95(admissionMs));
            metrics.put("hotCompletionTotalMs", completionTotal);
            metrics.put("accepted", accepted.size());
            metrics.put("hotSessionRowLockWaitersPeak", lockWaitPeak.get());
            Files.writeString(
                    Path.of("target/hot-reservation-metrics.json"),
                    JsonMapper.builder().build().writeValueAsString(metrics));
            monitor.shutdownNow();
        }
        var owner =
                jdbc.queryForMap(
                        "SELECT id,user_id FROM reservation_order WHERE session_id=5375 AND"
                                + " status='CONFIRMED' ORDER BY id LIMIT 1");
        long head =
                jdbc.queryForObject(
                        "SELECT id FROM waitlist_entry WHERE session_id=5375 AND status='WAITING'"
                                + " ORDER BY joined_at,id LIMIT 1",
                        Long.class);
        var cancellation =
                request(HotCommand.Kind.CANCEL_RESERVATION, ((Number) owner.get("id")).longValue());
        assertEquals(
                "ACCEPTED",
                service.submit(5375, ((Number) owner.get("user_id")).longValue(), SEED_AUTH_VERSION, cancellation)
                        .status());
        assertEquals("SUCCEEDED", awaitResult(5375, cancellation.requestId()).status());
        assertEquals(
                "SUCCESS",
                jdbc.queryForObject(
                        "SELECT status FROM waitlist_entry WHERE id=?", String.class, head));
        assertEquals(
                1999,
                count(
                        "SELECT COUNT(*) FROM waitlist_entry WHERE status='WAITING' AND"
                                + " session_id=?",
                        5375));
        assertEquals(0, count("SELECT remaining_capacity FROM activity_session WHERE id=?", 5375));
    }

    /** 同一台机器上的 Service 层对照，单独执行，使用隔离库和新建场次。 */
    @Test
    @Order(-1)
    @EnabledIfSystemProperty(named = "localhub.hot.benchmark.output", matches = "before|after|retry-baseline|retry-tuned")
    void measureHotReservationLoad() throws Exception {
        var allUsers = users(1600);
        assertEquals(1600, allUsers.size());
        var owners = jdbc.queryForList(
                "SELECT user_id FROM reservation_order WHERE session_id=5375 AND status='CONFIRMED' ORDER BY id",
                Long.class);
        var waiters = jdbc.queryForList(
                "SELECT user_id FROM waitlist_entry WHERE session_id=5375 AND status='WAITING' ORDER BY joined_at,id",
                Long.class);
        assertEquals(240, owners.size());
        assertEquals(2000, waiters.size());
        long interval = environment.getRequiredProperty(
                "localhub.hot-reservation.maintenance-interval-ms", Long.class);
        List<Map<String, Object>> rounds = new ArrayList<>();
        for (int round = 0; round < 4; round++) {
            long first = session(400);
            long second = session(400);
            long full = session(240);
            long spare = session(16);
            // 头部候补与预约用户按原种子顺序复制，避免修改种子场次。
            jdbc.update("UPDATE activity_session SET remaining_capacity=0 WHERE id=?", full);
            jdbc.batchUpdate("INSERT INTO reservation_order(user_id,session_id,status) VALUES (?,?,'CONFIRMED')",
                    owners.stream().map(user -> new Object[] {user, full}).toList());
            jdbc.batchUpdate("INSERT INTO waitlist_entry(user_id,session_id,status) VALUES (?,?,'WAITING')",
                    waiters.stream().map(user -> new Object[] {user, full}).toList());
            jdbc.batchUpdate("INSERT INTO waitlist_entry(user_id,session_id,status) VALUES (?,?,'WAITING')",
                    waiters.subList(0, 32).stream().map(user -> new Object[] {user, spare}).toList());
            lifecycle.warmup(first);
            lifecycle.warmup(second);
            lifecycle.warmup(full);
            var acceptedMs = Collections.synchronizedList(new ArrayList<Long>());
            var admissionMs = Collections.synchronizedList(new ArrayList<Long>());
            var cancellationsMs = Collections.synchronizedList(new ArrayList<Long>());
            var cancellationOrders = jdbc.queryForList(
                    "SELECT id,user_id FROM reservation_order WHERE session_id=? ORDER BY id", full);
            long started = System.nanoTime();
            try (var maintenance = Executors.newSingleThreadScheduledExecutor();
                 var callers = Executors.newFixedThreadPool(128)) {
                maintenance.scheduleWithFixedDelay(this.maintenance::tick, interval, interval, TimeUnit.MILLISECONDS);
                var submissions = new ArrayList<Callable<Void>>();
                for (int n = 0; n < allUsers.size(); n++) {
                    long id = n % 2 == 0 ? first : second;
                    long user = allUsers.get(n);
                    submissions.add(() -> {
                        long sent = System.nanoTime();
                        try {
                            var res = service.submit(id, user, SEED_AUTH_VERSION, request(HotCommand.Kind.RESERVE, null));
                            assertEquals("ACCEPTED", res.status());
                            acceptedMs.add(elapsedMs(sent));
                        } catch (BusinessException fullError) {
                            assertTrue(fullError.getMessage().contains("FULL"), fullError.getMessage());
                        }
                        admissionMs.add(elapsedMs(sent));
                        return null;
                    });
                }
                for (var order : cancellationOrders) {
                    submissions.add(() -> {
                        long sent = System.nanoTime();
                        long user = ((Number) order.get("user_id")).longValue();
                        long id = ((Number) order.get("id")).longValue();
                        var response = service.submit(full, user, SEED_AUTH_VERSION, request(HotCommand.Kind.CANCEL_RESERVATION, id));
                        assertEquals("ACCEPTED", response.status());
                        cancellationsMs.add(elapsedMs(sent));
                        return null;
                    });
                }
                Collections.shuffle(submissions, new Random(5371));
                for (var future : callers.invokeAll(submissions, 60, TimeUnit.SECONDS)) future.get();
                long ingress = elapsedMs(started);
                assertEquals(800, acceptedMs.size());
                assertEquals(240, cancellationsMs.size());
                String committed = "SELECT COUNT(*) FROM hot_command_result WHERE status='SUCCEEDED' AND session_id=?";
                await(() -> count(committed, first) + count(committed, second) + count(committed, full) == 1040, 60000);
                long completed = elapsedMs(started);
                String unsynced = "SELECT COUNT(*) FROM hot_command_result WHERE redis_synced=FALSE AND session_id=?";
                await(() -> count(unsynced, first) + count(unsynced, second) + count(unsynced, full) == 0, 60000);
                long synced = elapsedMs(started);
                assertEquals(waiters.subList(0, 240), jdbc.queryForList(
                        "SELECT user_id FROM waitlist_entry WHERE session_id=? AND status='SUCCESS' ORDER BY joined_at,id", Long.class, full));
                for (long id : List.of(first, second, full)) {
                    assertEquals(0, count("SELECT remaining_capacity FROM activity_session WHERE id=?", id));
                    assertEquals("0", field(id, "pendingCount"));
                    mapper.updatePhase(id, "DISABLED");
                }
                long promotionStart = System.nanoTime();
                lifecycle.warmup(spare);
                await(() -> count("SELECT COUNT(*) FROM waitlist_entry WHERE status='SUCCESS' AND session_id=?", spare) == 16, 60000);
                long promotion = elapsedMs(promotionStart);
                mapper.updatePhase(spare, "DISABLED");
                maintenance.shutdownNow();
                if (round > 0) {
                    rounds.add(Map.of(
                            "round", round,
                            "ingressMs", ingress,
                            "allRequestP95Ms", p95(admissionMs),
                            "acceptedP95Ms", p95(acceptedMs),
                            "cancelP95Ms", p95(cancellationsMs),
                            "allCommittedMs", completed,
                            "allRedisSyncedMs", synced,
                            "maintenance16Ms", promotion));
                }
            }
        }
        String label = System.getProperty("localhub.hot.benchmark.output");
        Files.writeString(
                Path.of("target/hot-benchmark-" + label + ".json"),
                JsonMapper.builder().build().writeValueAsString(
                        Map.of("rounds", rounds, "maintenanceIntervalMs", interval)));
    }

    /** 注入发布确认超时，记录真实日志位置与用户可查询的终态。 */
    @Test
    @Order(0)
    @EnabledIfSystemProperty(named = "localhub.hot.barrier.probe", matches = "true")
    void measurePublishBacklogAcrossPause() throws Exception {
        long id = session(128);
        lifecycle.warmup(id);
        var applicants = new LinkedHashMap<HotCommandRequest, Long>();
        users(128).forEach(user -> applicants.put(request(HotCommand.Kind.RESERVE, null), user));
        Set<String> initiallyStored = new HashSet<>();
        applicants.keySet().stream().limit(24).forEach(request -> initiallyStored.add(request.requestId()));
        var submittedAt = new ConcurrentHashMap<String, Long>();
        var received = new ConcurrentSkipListMap<Long, HotCommand>();
        var pendingAtBarrier = new AtomicInteger(-1);
        var confirmedButHidden = new AtomicInteger();
        var submitting = new AtomicBoolean(true);
        var publishingRecovered = new AtomicBoolean(false);
        var allowConsumption = new CountDownLatch(1);
        String publishPendingKey = HotPublishQueueCacheImpl.publishPendingKey(id);

        doAnswer(call -> {
            HotCommand command = call.getArgument(0);
            if (command.type() == HotCommand.Kind.BARRIER) {
                long pending = Objects.requireNonNull(redis.opsForZSet().zCard(publishPendingKey)) - 1;
                pendingAtBarrier.compareAndSet(-1, Math.toIntExact(pending));
                return call.callRealMethod();
            }
            if (publishingRecovered.get()) return call.callRealMethod();
            if (submitting.get()) {
                if (initiallyStored.contains(command.requestId()) && Boolean.TRUE.equals(call.callRealMethod())) {
                    confirmedButHidden.incrementAndGet();
                }
                Thread.sleep(config.getConfirmTimeoutMs());
            }
            return false;
        }).when(firstLog).publish(argThat(command -> command != null && command.sessionId() == id));
        doAnswer(call -> {
            HotCommand command = call.getArgument(0);
            assertTrue(allowConsumption.await(30, TimeUnit.SECONDS));
            received.put(call.getArgument(1), command);
            return call.callRealMethod();
        }).when(processor).process(argThat(command -> command != null && command.sessionId() == id),
                anyLong(), anyLong(), anyLong());

        long recoveredAt;
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<String>> submissions = applicants.entrySet().stream()
                    .<Callable<String>>map(entry -> () -> {
                        HotCommandRequest request = entry.getKey();
                        submittedAt.put(request.requestId(), System.nanoTime());
                        return service.submit(id, entry.getValue(), SEED_AUTH_VERSION, request).status();
                    }).toList();
            for (var result : callers.invokeAll(submissions, 15, TimeUnit.SECONDS)) {
                assertEquals("UNKNOWN", result.get());
            }
            submitting.set(false);
            assertEquals(24, confirmedButHidden.get());
            lifecycle.pause(id);
            assertEquals(HotSessionPhase.DRAINING, mapper.selectState(id).phase());
            long barrierAfter = mapper.selectState(id).barrierAfter();
            await(() -> clock.millis() >= barrierAfter, 10000);
            maintenance.tick();
            assertEquals(HotSessionPhase.DRAINING, mapper.selectState(id).phase());
            assertEquals(128L, diagnostics.publishBacklog(id).pendingCount());
            assertEquals(-1, pendingAtBarrier.get());

            recoveredAt = System.nanoTime();
            publishingRecovered.set(true);
            // 消费落后时，模拟恢复后的首轮补发与已写入日志的消息相遇。
            maintenance.tick();
        } finally {
            allowConsumption.countDown();
        }

        var terminal = new HashMap<String, HotCommandResponse>();
        var sinceSubmit = new HashMap<String, Long>();
        var sinceRecovery = new HashMap<String, Long>();
        awaitMaintenance(() -> {
            maintenance.tick();
            for (var entry : applicants.entrySet()) {
                String requestId = entry.getKey().requestId();
                if (terminal.containsKey(requestId)) continue;
                var result = service.query(id, entry.getValue(), requestId);
                if (Set.of("SUCCEEDED", "FAILED").contains(result.status())) {
                    terminal.put(requestId, result);
                    sinceSubmit.put(requestId, elapsedMs(submittedAt.get(requestId)));
                    sinceRecovery.put(requestId, elapsedMs(recoveredAt));
                }
            }
            return terminal.size() == applicants.size() && mapper.selectState(id).phase() == HotSessionPhase.PAUSED;
        }, 20000);

        long barrierOffset = received.entrySet().stream()
                .filter(entry -> entry.getValue().type() == HotCommand.Kind.BARRIER)
                .mapToLong(Map.Entry::getKey).findFirst().orElseThrow();
        Set<String> beforeBarrier = new HashSet<>();
        Set<String> afterBarrier = new HashSet<>();
        int messagesAfter = 0;
        int duplicateMessagesAfter = 0;
        for (var entry : received.entrySet()) {
            HotCommand command = entry.getValue();
            if (command.type() != HotCommand.Kind.RESERVE) continue;
            if (entry.getKey() < barrierOffset) {
                beforeBarrier.add(command.requestId());
            } else {
                messagesAfter++;
                boolean newAfterBarrier = afterBarrier.add(command.requestId());
                if (!newAfterBarrier || beforeBarrier.contains(command.requestId())) duplicateMessagesAfter++;
            }
        }
        var firstAppearedAfter = new HashSet<>(afterBarrier);
        firstAppearedAfter.removeAll(beforeBarrier);
        assertEquals(0, pendingAtBarrier.get());
        assertTrue(firstAppearedAfter.isEmpty());
        assertEquals(initiallyStored, terminal.entrySet().stream()
                .filter(entry -> entry.getValue().status().equals("SUCCEEDED"))
                .map(Map.Entry::getKey).collect(Collectors.toSet()));
        assertEquals(24, count("SELECT COUNT(*) FROM reservation_order WHERE session_id=?", id));
        assertEquals(128, count("SELECT COUNT(*) FROM hot_command_result WHERE session_id=?", id));
        var metrics = new LinkedHashMap<String, Object>();
        metrics.put("unknownOnSubmit", applicants.size());
        metrics.put("initiallyStoredDespiteMissingConfirmation", confirmedButHidden.get());
        metrics.put("pendingWhenBarrierSent", pendingAtBarrier.get());
        metrics.put("barrierOffset", barrierOffset);
        metrics.put("userMessagesAfterBarrier", messagesAfter);
        metrics.put("distinctRequestsAfterBarrier", afterBarrier.size());
        metrics.put("firstAppearedAfterBarrier", firstAppearedAfter.size());
        metrics.put("duplicateMessagesAfterBarrier", duplicateMessagesAfter);
        metrics.put("successTiming", queryTiming(sinceSubmit, sinceRecovery, initiallyStored));
        var failed = new HashSet<>(terminal.keySet());
        failed.removeAll(initiallyStored);
        metrics.put("failedTiming", queryTiming(sinceSubmit, sinceRecovery, failed));
        var failureReasons = new TreeMap<String, Integer>();
        failed.forEach(request -> failureReasons.merge(terminal.get(request).reason(), 1, Integer::sum));
        metrics.put("failureReasons", failureReasons);
        metrics.put("resumeWithUnpublishedRequest", probeResumeWithUnpublishedRequest());
        metrics.put("retryFairness", probeRetryFairness());
        metrics.put("parallelClaimers", probeParallelRetryClaim());
        String label = System.getProperty("localhub.hot.barrier.output", "after");
        metrics.put("maintenanceIntervalMs", maintenanceIntervalMs());
        Files.writeString(Path.of("target/hot-reservation-barrier-probe-" + label + ".json"),
                JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(metrics));
    }

    private Map<String, Object> probeResumeWithUnpublishedRequest() throws Exception {
        long id = session(1);
        long user = users(1).getFirst();
        var request = request(HotCommand.Kind.RESERVE, null);
        lifecycle.warmup(id);
        doReturn(false).when(firstLog).publish(argThat(command -> command != null
                && command.sessionId() == id && command.requestId().equals(request.requestId())));
        assertEquals("UNKNOWN", service.submit(id, user, SEED_AUTH_VERSION, request).status());
        lifecycle.pause(id);
        long barrierAfter = mapper.selectState(id).barrierAfter();
        await(() -> clock.millis() >= barrierAfter, 10000);
        maintenance.tick();
        assertEquals(HotSessionPhase.DRAINING, mapper.selectState(id).phase());
        assertEquals(1L, diagnostics.publishBacklog(id).pendingCount());
        assertNotNull(diagnostics.publishBacklog(id).oldestPendingAgeMs());
        assertThrows(BusinessException.class, () -> lifecycle.resume(id));
        // 模拟旧版本留下的 PAUSED，仍要保留待发布记录。
        mapper.updatePhase(id, "PAUSED");
        assertThrows(BusinessException.class, () -> lifecycle.resume(id));
        mapper.updatePhase(id, "DRAINING");
        HotCommandResponse before = service.query(id, user, request.requestId());
        long generationBefore = mapper.selectState(id).generation();
        // 模拟发布恢复。旧代次先处理原申请，再允许开启新代次。
        long recoveredAt = System.nanoTime();
        doCallRealMethod().when(firstLog).publish(argThat(command -> command != null
                && command.sessionId() == id && command.requestId().equals(request.requestId())));
        awaitMaintenance(() -> {
            maintenance.tick();
            return mapper.selectState(id).phase() == HotSessionPhase.PAUSED;
        }, 15000);
        long recoveryToPausedMs = elapsedMs(recoveredAt);
        lifecycle.resume(id);
        HotCommandResponse after = service.query(id, user, request.requestId());
        assertEquals("FAILED", after.status());
        assertEquals("申请未在发送时限内持久入队", after.reason());
        return Map.of("resumeRejectedWhilePending", true,
                "recoveryToPausedMs", recoveryToPausedMs,
                "cacheHasRequestAfterResume", admissionCache.command(id, request.requestId()) != null,
                "databaseHasResultAfterResume", mapper.selectResult(id, request.requestId()) != null,
                "generationBefore", generationBefore, "generationAfter", mapper.selectState(id).generation(),
                "statusBeforeResume", before.status(), "statusAfterResume", after.status(),
                "reasonAfterResume", after.reason());
    }

    private Map<String, Object> probeRetryFairness() throws Exception {
        long id = session(105);
        lifecycle.warmup(id);
        var head = new HashSet<String>();
        var tail = new ArrayList<String>();
        var attempts = new ConcurrentHashMap<String, Integer>();
        var priming = new AtomicBoolean(true);
        var slowOnce = new AtomicBoolean(true);
        doAnswer(call -> {
            HotCommand command = call.getArgument(0);
            if (priming.get()) return false;
            attempts.merge(command.requestId(), 1, Integer::sum);
            if (slowOnce.getAndSet(false)) Thread.sleep(600);
            if (head.contains(command.requestId())) return false;
            return call.callRealMethod();
        }).when(firstLog).publish(argThat(command -> command != null && command.sessionId() == id));

        List<Long> applicants = users(105);
        for (int i = 0; i < applicants.size(); i++) {
            var request = request(HotCommand.Kind.RESERVE, null);
            assertEquals("UNKNOWN", service.submit(id, applicants.get(i), SEED_AUTH_VERSION, request).status());
            if (i < 100) head.add(request.requestId());
            else tail.add(request.requestId());
        }
        long admittedAt = System.nanoTime();
        priming.set(false);
        await(() -> Objects.equals(105L, publishQueue.pendingPublishStats(id, mapper.selectState(id).generation()).dueRetryCount()), 5000);
        maintenance.tick();
        assertEquals(1, attempts.size(), "首条耗尽预算时，本轮不能开始第二次补发");
        String first = attempts.keySet().iterator().next();
        maintenance.tick();
        assertEquals(1, attempts.get(first), "下一轮应跳过仍在退避的申请");
        awaitMaintenance(() -> {
            maintenance.tick();
            return tail.stream().allMatch(requestId -> mapper.selectResult(id, requestId) != null);
        }, 15000);
        assertEquals(100L, diagnostics.publishBacklog(id).pendingCount());
        assertTrue(attempts.keySet().containsAll(head));
        return Map.of("persistentlyUnconfirmedHead", head.size(), "tailReachedTerminal", tail.size(),
                "firstTickAttempts", 1, "tailLastResultMsAfterPriming", elapsedMs(admittedAt));
    }

    private int probeParallelRetryClaim() throws Exception {
        long id = session(2);
        lifecycle.warmup(id);
        long generation = mapper.selectState(id).generation();
        for (long user : users(2))
            admissionCache.admit(id, user, SEED_AUTH_VERSION, request(HotCommand.Kind.RESERVE, null), true, generation);
        await(() -> Objects.equals(2L, publishQueue.pendingPublishStats(id, generation).dueRetryCount()), 8000);
        HotPublishQueueCache secondPublishQueue = new HotPublishQueueCacheImpl(redis, JsonMapper.builder().build(), config);
        try (var callers = Executors.newFixedThreadPool(2)) {
            var firstClaim = callers.submit(() -> publishQueue.claimDuePublish(id, generation));
            var secondClaim = callers.submit(() -> secondPublishQueue.claimDuePublish(id, generation));
            var first = firstClaim.get(5, TimeUnit.SECONDS);
            var second = secondClaim.get(5, TimeUnit.SECONDS);
            assertNotEquals(first.command().requestId(), second.command().requestId());
            assertNull(publishQueue.claimDuePublish(id, generation));
            assertEquals(2L, publishQueue.pendingPublishCount(id, generation));
            String pendingKey = HotPublishQueueCacheImpl.publishPendingKey(id);
            Double lease = redis.opsForZSet().score(pendingKey, first.command().requestId());
            publishQueue.deferInitialPublish(first.command());
            assertEquals(lease, redis.opsForZSet().score(pendingKey, first.command().requestId()));
            publishQueue.markAccepted(second.command());
            publishQueue.deferInitialPublish(second.command());
            publishQueue.deferFailedPublish(second);
            assertEquals(1L, publishQueue.pendingPublishCount(id, generation));

            publishQueue.deferFailedPublish(first);
            var next = new AtomicReference<HotPublishQueueCache.PublishRetry>();
            await(() -> {
                next.set(publishQueue.claimDuePublish(id, generation));
                return next.get() != null;
            }, 2000);
            assertEquals(first.attempt() + 1, next.get().attempt());
            Double score = redis.opsForZSet().score(pendingKey, first.command().requestId());
            publishQueue.deferFailedPublish(first);
            assertEquals(score, redis.opsForZSet().score(pendingKey, first.command().requestId()));
        }
        return 2;
    }

    private Map<String, Long> queryTiming(Map<String, Long> sinceSubmit,
                                          Map<String, Long> sinceRecovery, Set<String> ids) {
        List<Long> total = ids.stream().map(sinceSubmit::get).toList();
        List<Long> recovered = ids.stream().map(sinceRecovery::get).toList();
        return Map.of("minMs", Collections.min(total), "p95Ms", p95(total), "maxMs", Collections.max(total),
                "recoveryToResultP95Ms", p95(recovered), "recoveryToLastResultMs", Collections.max(recovered));
    }

    private static long elapsedMs(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private long p95(List<Long> values) {
        var sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        return sorted.get((int) Math.ceil(sorted.size() * .95) - 1);
    }

    @Test
    @Order(7)
    void runtimeRemoval_shouldDrainAcceptedCommandsAndAllowReaddingWithNextGeneration() throws Exception {
        long id = session(4);
        List<Long> users = users(4);
        assertEquals(HotSessionPhase.PENDING, lifecycle.addHotspot(id).phase());
        assertTrue(lifecycle.hotspotSessionIds().contains(id));
        ordinary.createReservation(users.get(0), new CreateReservationRequest(id), "0");
        lifecycle.warmup(id);
        assertEquals(HotSessionPhase.READY, mapper.selectState(id).phase());

        HotCommandRequest booked = request(HotCommand.Kind.RESERVE, null);
        AtomicBoolean blocked = new AtomicBoolean(true);
        doAnswer(invocation -> {
            HotCommand command = invocation.getArgument(0);
            if (blocked.get() && command.requestId().equals(booked.requestId())) {
                throw new TransientDataAccessResourceException("暂缓建单以验证退出排空");
            }
            return invocation.callRealMethod();
        }).when(processor).process(any(), anyLong(), anyLong(), anyLong());
        try {
            assertEquals("ACCEPTED", service.submit(id, users.get(1), SEED_AUTH_VERSION, booked).status());
            assertNull(mapper.selectResult(id, booked.requestId()));
            assertEquals(HotSessionPhase.REMOVAL_DRAINING, lifecycle.removeHotspot(id).phase());
            assertFalse(lifecycle.hotspotSessionIds().contains(id));
            assertThrows(BusinessException.class,
                    () -> service.submit(id, users.get(2), SEED_AUTH_VERSION, request(HotCommand.Kind.RESERVE, null)));
            assertThrows(BusinessException.class,
                    () -> ordinary.createReservation(users.get(2), new CreateReservationRequest(id), "0"));
        } finally {
            blocked.set(false);
        }
        await(() -> {
            maintenance.tick();
            return mapper.selectState(id).phase() == HotSessionPhase.DISABLED;
        }, 15000);
        assertEquals("SUCCEEDED", service.query(id, users.get(1), booked.requestId()).status());
        assertEquals(0, count("SELECT COUNT(*) FROM hot_command_result WHERE session_id=? AND NOT redis_synced", id));
        assertFalse(firstLog.attachedSessionIds().contains(id));
        lifecycle.warmup(id); // 模拟另一实例拿到移除前的名单。
        assertEquals(HotSessionPhase.DISABLED, mapper.selectState(id).phase());
        ordinary.createReservation(users.get(2), new CreateReservationRequest(id), "0");

        assertEquals(HotSessionPhase.PENDING, lifecycle.addHotspot(id).phase());
        lifecycle.warmup(id);
        assertEquals(2, mapper.selectState(id).generation());
        assertEquals("1", field(id, "dbRemaining"));
        HotCommandRequest fourth = request(HotCommand.Kind.RESERVE, null);
        assertEquals("ACCEPTED", service.submit(id, users.get(3), SEED_AUTH_VERSION, fourth).status());
        assertEquals("SUCCEEDED", awaitResult(id, fourth.requestId()).status());
    }

    @Test
    @Order(8)
    void confirmedMessage_shouldSurviveLossOfStreamLeader() throws Exception {
        long id = session(1);
        lifecycle.warmup(id);
        long user = users(1).getFirst();
        var request = request(HotCommand.Kind.RESERVE, null);
        AtomicBoolean unavailable = new AtomicBoolean(true);
        CountDownLatch attempted = new CountDownLatch(1);
        doAnswer(
                        call -> {
                            HotCommand command = call.getArgument(0);
                            if (command.requestId().equals(request.requestId())
                                    && unavailable.get()) {
                                attempted.countDown();
                                throw new TransientDataAccessResourceException("模拟订单尚未提交");
                            }
                            return call.callRealMethod();
                        })
                .when(processor)
                .process(any(), anyLong(), anyLong(), anyLong());
        assertEquals("ACCEPTED", service.submit(id, user, SEED_AUTH_VERSION, request).status());
        assertTrue(attempted.await(5, TimeUnit.SECONDS));
        var http = HttpClient.newHttpClient();
        var metadata =
                http.send(
                        HttpRequest.newBuilder(
                                        URI.create(
                                                "http://127.0.0.1:15682/api/queues/%2F/"
                                                        + SCHEMA
                                                        + ".hot."
                                                        + id))
                                .header(
                                        "Authorization",
                                        "Basic "
                                                + Base64.getEncoder()
                                                        .encodeToString(
                                                                "hot_test:localhub-hot-it-only"
                                                                        .getBytes(StandardCharsets.UTF_8)))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, metadata.statusCode());
        var info = JsonMapper.builder().build().readTree(metadata.body());
        assertEquals(3, info.get("members").size());
        String leader = info.get("leader").asString();
        assertTrue(leader.matches("rabbit@hot-rmq-[123]"));
        int node = Character.digit(leader.charAt(leader.length() - 1), 10);
        String container = "localhub-hot-it-rabbit" + node + "-1";
        try {
            assertEquals(
                    0,
                    new ProcessBuilder("docker", "kill", container)
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .start()
                            .waitFor());
            unavailable.set(false);
            // 集群选主与 Stream 客户端重连可能超过普通命令的等待时间。
            await(() -> mapper.selectResult(id, request.requestId()) != null, 45000);
            assertEquals("SUCCEEDED", mapper.selectResult(id, request.requestId()).status());
            assertEquals(
                    1,
                    count(
                            "SELECT COUNT(*) FROM reservation_order WHERE session_id=? AND"
                                    + " status='CONFIRMED'",
                            id));
        } finally {
            unavailable.set(false);
            assertEquals(
                    0,
                    new ProcessBuilder("docker", "start", container)
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .start()
                            .waitFor());
            await(() -> streamPortReady(15551 + node), 30000);
        }
    }

    private boolean streamPortReady(int port) {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (IOException notReady) {
            return false;
        }
    }

    @Test
    @Order(9)
    void twoApplicationInstances_shouldTakeOverConsumerWithoutDuplicateOrders() throws Exception {
        long id = session(3);
        awaitAttachment(lifecycle, maintenance, firstLog, id);
        try (ConfigurableApplicationContext second =
                new SpringApplicationBuilder(LocalHubApplication.class)
                        .profiles("local")
                        .run(
                                "--server.port=0",
                                "--spring.datasource.url="
                                        + environment.getProperty("spring.datasource.url"),
                                "--spring.datasource.username="
                                        + environment.getProperty("spring.datasource.username"),
                                "--spring.datasource.password="
                                        + environment.getProperty("spring.datasource.password"),
                                "--spring.rabbitmq.username=hot_test",
                                "--spring.rabbitmq.password=localhub-hot-it-only",
                                "--spring.data.redis.cluster.nodes=127.0.0.1:7401,127.0.0.1:7402,127.0.0.1:7403",
                                "--localhub.hot-reservation.enabled=true",
                                "--localhub.hot-reservation.initial-delay-ms=3600000",
                                "--localhub.hot-reservation.stream-port=15552",
                                "--localhub.hot-reservation.stream-host=127.0.0.1",
                                "--localhub.hot-reservation.stream-nodes=127.0.0.1:15552,127.0.0.1:15553,127.0.0.1:15554",
                                "--localhub.hot-reservation.stream-prefix=" + SCHEMA + ".hot.",
                                "--localhub.hot-reservation.session-ids=" + id,
                                "--localhub.waitlist.maintenance.enabled=false",
                                "--localhub.waitlist.allocation.enabled=false",
                                "--localhub.outbox.processing.enabled=false",
                                "--localhub.outbox.publication.enabled=false",
                                "--localhub.messaging.rabbitmq.enabled=false")) {
            var b = second.getBean(HotReservationService.class);
            var secondLifecycle = second.getBean(HotSessionLifecycleService.class);
            var secondMaintenance = second.getBean(HotSessionMaintenanceService.class);
            var secondLog = second.getBean(RabbitHotCommandLog.class);
            awaitAttachment(secondLifecycle, secondMaintenance, secondLog, id);

            long retired = session(1);
            awaitAttachment(lifecycle, maintenance, firstLog, retired);
            awaitAttachment(secondLifecycle, secondMaintenance, secondLog, retired);
            assertTrue(firstLog.attachedSessionIds().contains(retired));
            assertTrue(secondLog.attachedSessionIds().contains(retired));
            long user = users(1).getFirst();
            jdbc.batchUpdate("""
                    INSERT INTO hot_command_result(session_id, request_id, user_id, command_type, generation,
                        stream_offset, status, remaining_capacity, waiting_count)
                    VALUES (?, ?, ?, 'RESERVE', 1, ?, 'FAILED', 1, 0)
                    """, java.util.stream.IntStream.range(0, 260)
                    .mapToObj(offset -> new Object[]{retired, UUID.randomUUID().toString(), user, offset}).toList());
            mapper.updatePhase(retired, "RETIRING");
            maintenance.tick();
            assertEquals(HotSessionPhase.RETIRED, mapper.selectState(retired).phase());
            assertEquals(0, count("SELECT COUNT(*) FROM hot_command_result WHERE session_id=? AND NOT redis_synced", retired));
            assertFalse(firstLog.attachedSessionIds().contains(retired));
            secondMaintenance.tick();
            assertFalse(secondLog.attachedSessionIds().contains(retired));

            List<Long> users = users(2);
            var first = request(HotCommand.Kind.RESERVE, null);
            assertEquals("ACCEPTED", b.submit(id, users.get(0), SEED_AUTH_VERSION, first).status());
            assertEquals("SUCCEEDED", awaitResult(id, first.requestId()).status());
            long fence = mapper.selectState(id).consumerFence();
            // 关闭当前应用的 Stream 连接，另一应用接管相同消费者组。
            ((RabbitHotCommandLog) environmentBeanLog()).close();
            await(() -> mapper.selectState(id).consumerFence() > fence, 15000);
            var next = request(HotCommand.Kind.RESERVE, null);
            assertEquals("ACCEPTED", b.submit(id, users.get(1), SEED_AUTH_VERSION, next).status());
            assertEquals("SUCCEEDED", awaitResult(id, next.requestId()).status());
            assertEquals(
                    1, count("SELECT remaining_capacity FROM activity_session WHERE id=?", id));
        }
    }

    private void awaitAttachment(HotSessionLifecycleService running, HotSessionMaintenanceService runningMaintenance,
                                 RabbitHotCommandLog log, long id) throws Exception {
        await(() -> {
            try {
                running.warmup(id);
                return log.attachedSessionIds().contains(id) && mapper.selectState(id).phase() == HotSessionPhase.READY;
            } catch (com.rabbitmq.stream.StreamException unavailable) {
                // 等上一个故障注入用例重启的节点完成 Stream 协议恢复。
                return false;
            }
        }, 15000, 250);
    }

    @Test
    @EnabledIfSystemProperty(named = "localhub.hot.failover.acceptance", matches = "true")
    void staleRedisReplica_shouldDrainAndRebuildFromMysql() throws Exception {
        long id = session(3);
        var applicants = users(4);
        assertEquals(4, applicants.size());
        lifecycle.warmup(id);
        var before = mapper.selectState(id);
        String stateKey = HotSessionStateCacheImpl.stateKey(id);
        String requestsKey = stateKey.replace(":state", ":requests");
        String readyKey = "localhub:auth:{auth-revocation}:ready";
        redis.opsForValue().set(readyKey, "1");

        int slot = Integer.parseInt(redisCli(7401, "CLUSTER", "KEYSLOT", Long.toString(id)));
        var nodes = redisCli(7401, "CLUSTER", "NODES").lines().map(line -> line.split(" ")).toList();
        assertEquals(6, nodes.size());
        var primary = nodes.stream().filter(row -> row[2].contains("master")
                && Arrays.stream(row).skip(8).anyMatch(range -> ownsSlot(range, slot))).findFirst().orElseThrow();
        var replica = nodes.stream().filter(row -> row[2].contains("slave") && row[3].equals(primary[0]))
                .findFirst().orElseThrow();
        int oldPort = isolatedRedisPort(primary[1]);
        int newPort = isolatedRedisPort(replica[1]);
        for (int port : List.of(oldPort, newPort)) {
            String dir = redisCli(port, "CONFIG", "GET", "dir").lines().reduce((a, b) -> b).orElseThrow();
            assertEquals(Path.of(Objects.requireNonNull(System.getProperty("localhub.hot.failover.redis-dir")))
                    .resolve("node-" + port).toRealPath(),
                    Path.of(dir.replaceFirst("^/cygdrive/([a-zA-Z])/", "$1:/")).toRealPath());
        }
        assertTrue(redisCli(newPort, "CONFIG", "GET", "cluster-replica-no-failover").endsWith("no"));
        await(() -> redisCli(oldPort, "WAIT", "1", "100").equals("1")
                && redisCli(newPort, "INFO", "replication").contains("master_link_status:up"), 10000);
        String replicaClients = redisCli(oldPort, "CLIENT", "LIST", "TYPE", "REPLICA");
        assertEquals(1, replicaClients.lines().count());
        String clientId = replicaClients.split(" ")[0].substring("id=".length());
        assertEquals("OK", redisCli(newPort, "CONFIG", "SET", "masterauth", "isolated-failover-fixture"));
        assertEquals("1", redisCli(oldPort, "CLIENT", "KILL", "ID", clientId));
        await(() -> redisCli(newPort, "INFO", "replication").contains("master_link_status:down"), 3000);

        var a = request(HotCommand.Kind.RESERVE, null);
        var b = request(HotCommand.Kind.RESERVE, null);
        var c = request(HotCommand.Kind.RESERVE, null);
        var overCapacity = request(HotCommand.Kind.RESERVE, null);
        String remainingSql = "SELECT remaining_capacity FROM activity_session WHERE id=?";
        String ordersSql = "SELECT COUNT(*) FROM reservation_order WHERE session_id=? AND status='CONFIRMED'";
        String syncedSql = "SELECT COUNT(*) FROM hot_command_result WHERE session_id=? AND redis_synced";
        assertEquals("ACCEPTED", service.submit(id, applicants.get(0), SEED_AUTH_VERSION, a).status());
        var resultA = awaitResult(id, a.requestId());
        assertEquals("SUCCEEDED", resultA.status());
        await(() -> {
            maintenance.tick();
            return count(syncedSql, id) == 1;
        }, 5000);
        assertEquals("SETTLED", redis.opsForHash().get(requestsKey, "cmd:" + a.requestId()));
        assertEquals(2, count(remainingSql, id));

        var holdB = new AtomicBoolean(true);
        var reachedB = new CountDownLatch(1);
        doAnswer(call -> {
            HotCommand command = call.getArgument(0);
            if (command.requestId().equals(b.requestId()) && holdB.get()) {
                reachedB.countDown();
                throw new TransientDataAccessResourceException("验收暂缓消费 B");
            }
            return call.callRealMethod();
        }).when(processor).process(any(), anyLong(), anyLong(), anyLong());
        doAnswer(call -> {
            if (holdB.get()) return false;
            return call.callRealMethod();
        }).when(firstLog).publish(argThat(command -> command != null && command.requestId().equals(c.requestId())));
        try {
            assertEquals("ACCEPTED", service.submit(id, applicants.get(1), SEED_AUTH_VERSION, b).status());
            assertTrue(reachedB.await(5, TimeUnit.SECONDS));
            assertNull(mapper.selectResult(id, b.requestId()));
            assertEquals("UNKNOWN", service.submit(id, applicants.get(2), SEED_AUTH_VERSION, c).status());
            assertEquals("2", field(id, "pendingCount"));
            // 此处起夹具停止提交该场次的新命令，只推进查询、维护和旧代消费。
            var netstat = new ProcessBuilder("netstat", "-ano", "-p", "tcp").start();
            long pid = new String(netstat.getInputStream().readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(line -> line.strip().split("\\s+"))
                    .filter(row -> row.length == 5 && row[1].equals("127.0.0.1:" + oldPort)
                            && row[2].equals("0.0.0.0:0"))
                    .mapToLong(row -> Long.parseLong(row[4])).findFirst().orElseThrow();
            assertEquals(0, netstat.waitFor());
            var process = ProcessHandle.of(pid).orElseThrow();
            assertTrue(process.info().command().orElseThrow().toLowerCase(Locale.ROOT).endsWith("redis-server.exe"));
            long t0 = System.nanoTime();
            assertTrue(process.destroyForcibly());
            await(() -> redisCli(newPort, "ROLE").startsWith("master")
                    && redisCli(newPort, "CLUSTER", "INFO").contains("cluster_state:ok"), 30000, 75);
            long slots = System.nanoTime();
            await(() -> {
                try {
                    return "READY".equals(field(id, "phase"));
                } catch (org.springframework.dao.DataAccessException unavailable) {
                    return false;
                }
            }, 45000, 75);
            long lettuce = System.nanoTime();

            assertTrue(stateCache.healthy(id), "五键存在且仍为 READY");
            assertEquals("3", field(id, "dbRemaining"));
            assertEquals(Long.toString(before.processedOffset()), field(id, "balanceSnapshotOffset"));
            assertNull(redis.opsForHash().get(requestsKey, "cmd:" + a.requestId()));
            assertEquals(2, count(remainingSql, id));
            assertEquals(1, count(syncedSql, id));
            maintenance.tick();
            assertEquals(HotSessionPhase.READY, mapper.selectState(id).phase());

            long admin = jdbc.queryForObject("SELECT id FROM app_user WHERE system_role='ADMIN' LIMIT 1", Long.class);
            String token = jwtIssuer.issueAccessToken(admin, SystemRole.ADMIN, SEED_AUTH_VERSION).getTokenValue();
            assertEquals("DRAINING", adminHotAction(id, "pause", token).get("phase").asString());
            holdB.set(false);
            await(() -> {
                maintenance.tick();
                return mapper.selectState(id).phase() == HotSessionPhase.PAUSED;
            }, 15000);
            var paused = mapper.selectState(id);
            long drained = System.nanoTime();
            var resultB = mapper.selectResult(id, b.requestId());
            assertEquals("SUCCEEDED", resultB.status());
            assertTrue(paused.processedOffset() > resultB.streamOffset());
            assertEquals(resultA.businessId(), service.submit(id, applicants.get(0), SEED_AUTH_VERSION, a).businessId());
            assertEquals(1, count(remainingSql, id));
            assertEquals(2, count(ordersSql, id));
            assertEquals("UNKNOWN", service.query(id, applicants.get(2), c.requestId()).status());
            assertNull(mapper.selectResult(id, c.requestId()));

            assertEquals("READY", adminHotAction(id, "resume", token).get("phase").asString());
            assertEquals(before.generation() + 1, mapper.selectState(id).generation());
            assertEquals("1", field(id, "dbRemaining"));
            assertEquals(Long.toString(paused.processedOffset()), field(id, "balanceSnapshotOffset"));
            assertEquals("ACCEPTED", service.submit(id, applicants.get(2), SEED_AUTH_VERSION, c).status());
            assertEquals("SUCCEEDED", awaitResult(id, c.requestId()).status());
            maintenance.tick();
            var full = assertThrows(BusinessException.class,
                    () -> service.submit(id, applicants.get(3), SEED_AUTH_VERSION, overCapacity));
            assertTrue(full.getMessage().contains("FULL"));
            assertEquals(0, count(remainingSql, id));
            assertEquals(3, count(ordersSql, id));
            assertEquals(3, count("SELECT COUNT(*) FROM hot_command_result WHERE session_id=?", id));
            System.out.printf("HOT_FAILOVER slot=%d old=%d new=%d g=%d slotsMs=%d lettuceMs=%d "
                            + "pausedMs=%d completeMs=%d aOffset=%d bOffset=%d barrierOffset=%d orders=3 remaining=0%n",
                    slot, oldPort, newPort, before.generation(), TimeUnit.NANOSECONDS.toMillis(slots - t0),
                    TimeUnit.NANOSECONDS.toMillis(lettuce - t0), TimeUnit.NANOSECONDS.toMillis(drained - t0),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0), resultA.streamOffset(),
                    resultB.streamOffset(), paused.processedOffset());
        } finally {
            holdB.set(false);
        }
    }

    private boolean ownsSlot(String range, int slot) {
        if (!range.matches("[0-9]+(-[0-9]+)?")) return false;
        String[] bounds = range.split("-");
        return slot >= Integer.parseInt(bounds[0]) && slot <= Integer.parseInt(bounds[bounds.length - 1]);
    }

    private int isolatedRedisPort(String nodeAddress) {
        assertTrue(nodeAddress.startsWith("127.0.0.1:"));
        int port = Integer.parseInt(nodeAddress.split("[:@]")[1]);
        assertTrue(port >= 7401 && port <= 7406);
        return port;
    }

    private String redisCli(int port, String... arguments) {
        var command = new ArrayList<>(List.of("redis-cli.exe", "-p", Integer.toString(port), "--raw"));
        command.addAll(List.of(arguments));
        try {
            var process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            assertEquals(0, process.waitFor(), output);
            return output;
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private tools.jackson.databind.JsonNode adminHotAction(long id, String action, String token) throws Exception {
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + environment.getRequiredProperty("local.server.port")
                                + "/api/admin/hot-sessions/" + id + "/" + action))
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return JsonMapper.builder().build().readTree(response.body()).get("data");
    }

    private RabbitHotCommandLog environmentBeanLog() {
        return firstLog;
    }

    private HotCommandRequest request(HotCommand.Kind kind, Long target) {
        return new HotCommandRequest(UUID.randomUUID().toString(), kind, target);
    }

    private String field(long id, String name) {
        return Objects.toString(
                redis.opsForHash().get(HotSessionStateCacheImpl.stateKey(id), name));
    }

    private int count(String sql, long id) {
        return jdbc.queryForObject(sql, Integer.class, id);
    }

    private List<Long> users(int n) {
        return jdbc.queryForList("SELECT id FROM app_user WHERE status='ENABLED' AND auth_version=0 ORDER BY id LIMIT " + n, Long.class);
    }

    private HotResult awaitResult(long id, String request) throws Exception {
        await(() -> mapper.selectResult(id, request) != null, 15000);
        return mapper.selectResult(id, request);
    }

    private void await(BooleanSupplier condition, long timeout) throws Exception {
        await(condition, timeout, 100);
    }

    private long maintenanceIntervalMs() {
        return environment.getRequiredProperty("localhub.hot-reservation.maintenance-interval-ms", Long.class);
    }

    private void awaitMaintenance(BooleanSupplier condition, long timeout) throws Exception {
        await(condition, timeout, maintenanceIntervalMs());
    }

    private void await(BooleanSupplier condition, long timeout, long interval) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) fail("等待业务条件超时");
            Thread.sleep(interval);
        }
    }

    private long session(int capacity) {
        assertEquals(SCHEMA, jdbc.queryForObject("SELECT DATABASE()", String.class));
        var key = new GeneratedKeyHolder();
        LocalDateTime now = LocalDateTime.now(clock);
        jdbc.update(
                c -> {
                    var s =
                            c.prepareStatement(
                                    """
INSERT INTO activity_session(activity_id,start_time,end_time,booking_start_time,booking_end_time,capacity,remaining_capacity,status)
VALUES(1606,?,?,?,?,?,?,'SCHEDULED')
""",
                                    Statement.RETURN_GENERATED_KEYS);
                    s.setObject(1, now.plusHours(2));
                    s.setObject(2, now.plusHours(3));
                    s.setObject(3, now.minusHours(1));
                    s.setObject(4, now.plusHours(1));
                    s.setInt(5, capacity);
                    s.setInt(6, capacity);
                    return s;
                },
                key);
        long id = key.getKey().longValue();
        var ids = new ArrayList<>(config.getSessionIds());
        ids.add(id);
        config.setSessionIds(ids);
        return id;
    }
}
