package com.localhub.activity.service.impl;

import com.localhub.activity.config.PublicActivityDetailWarmupProperties;
import com.localhub.activity.dto.PublicActivityDetailResponse;
import com.localhub.activity.job.PublicActivityDetailWarmupJob;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activity.service.ActivityService;
import com.localhub.activitysession.dto.UpdateActivitySessionRequest;
import com.localhub.activitysession.service.ActivitySessionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 在种子库的独立副本与 Redis Cluster 中验证活动详情缓存和热点预热。 */
@ActiveProfiles("local")
@EnabledIfSystemProperty(named = "localhub.benchmark.schema", matches = "localhub_bench_[0-9a-f]{12}")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(properties = {
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false",
        "localhub.outbox.publication.enabled=false",
        "localhub.messaging.rabbitmq.enabled=false",
        "localhub.activity.detail-warmup.enabled=false",
        "localhub.activity.detail-warmup.activity-ids[0]=1606",
        "spring.data.redis.cluster.nodes=127.0.0.1:7401,127.0.0.1:7402,127.0.0.1:7403"
})
class PublicActivityDetailCacheIT {
    private static final String SCHEMA = System.getProperty("localhub.benchmark.schema");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private StringRedisTemplate redis;
    @Autowired private JsonMapper json;
    @Autowired private Clock clock;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ActivityService activityService;
    @Autowired private ActivitySessionService activitySessionService;
    @MockitoSpyBean private ActivityMapper mapper;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://127.0.0.1:3306/" + SCHEMA);
    }

    @Test
    void ordinaryActivity_shouldReuseMetadataAndReadLiveSessionsAndPublicationState() throws Exception {
        assertEquals(SCHEMA, jdbc.queryForObject("SELECT DATABASE()", String.class));
        var seed = jdbc.queryForMap("""
                SELECT a.id, a.category_id, a.venue_id, s.id AS session_id
                FROM activity a JOIN activity_session s ON s.activity_id = a.id
                WHERE a.status = 'PUBLISHED' AND s.status = 'SCHEDULED'
                  AND s.start_time > ? AND s.booking_end_time > ? AND s.remaining_capacity > 0
                  AND a.id NOT IN (1606, 1607)
                ORDER BY a.id, s.id LIMIT 1
                """, LocalDateTime.now(clock), LocalDateTime.now(clock));
        long id = ((Number) seed.get("id")).longValue();
        long sessionId = ((Number) seed.get("session_id")).longValue();
        String key = detailKey(id);
        redis.delete(key);

        JsonNode cold = detail(id);
        verify(mapper).selectPublishedDetailById(id);
        assertEquals(cold, detail(id));
        verify(mapper).selectPublishedDetailById(id);
        Long ttl = redis.getExpire(key, TimeUnit.SECONDS);
        assertNotNull(ttl);
        assertTrue(ttl > 590 && ttl <= 720);

        int remaining = remaining(cold, sessionId);
        assertEquals(1, jdbc.update("""
                UPDATE activity_session SET remaining_capacity = remaining_capacity - 1 WHERE id = ?
                """, sessionId));
        assertEquals(remaining - 1, remaining(detail(id), sessionId));
        verify(mapper).selectPublishedDetailById(id);

        String title = "缓存验证-" + UUID.randomUUID();
        jdbc.update("UPDATE activity SET title = ?, updated_at = DATE_ADD(updated_at, INTERVAL 1 SECOND) WHERE id = ?",
                title, id);
        assertEquals(title, detail(id).path("title").asString());

        String category = "分类验证-" + UUID.randomUUID();
        jdbc.update("""
                UPDATE activity_category SET name = ?, updated_at = DATE_ADD(updated_at, INTERVAL 1 SECOND)
                WHERE id = ?
                """, category, seed.get("category_id"));
        assertEquals(category, detail(id).path("categoryName").asString());

        String venue = "场馆验证-" + UUID.randomUUID();
        jdbc.update("UPDATE venue SET name = ?, updated_at = DATE_ADD(updated_at, INTERVAL 1 SECOND) WHERE id = ?",
                venue, seed.get("venue_id"));
        assertEquals(venue, detail(id).path("venueName").asString());
        verify(mapper, times(4)).selectPublishedDetailById(id);

        jdbc.update("UPDATE activity_session SET status = 'CANCELLED' WHERE activity_id = ?", id);
        assertTrue(detail(id).path("sessions").isEmpty());
        verify(mapper, times(4)).selectPublishedDetailById(id);

        jdbc.update("UPDATE activity SET status = 'CANCELLED' WHERE id = ?", id);
        mvc.perform(get("/api/activities/{id}", id)).andExpect(status().isNotFound());
        verify(mapper, times(4)).selectPublishedDetailById(id);
    }

    @Test
    void warmup_shouldLoadOnceAcrossJobsAndRefreshBeforeExpiry() throws Exception {
        long id = 1606;
        clearSnapshot(id);
        String key = detailKey(id);
        String leaseKey = key + ":warmup-lease";
        redis.delete(List.of(key, leaseKey));

        var hotspots = hotspots(List.of(id));
        var firstMapper = mock(ActivityMapper.class);
        var loading = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(firstMapper.selectPublishedDetailVersionById(id))
                .thenAnswer(invocation -> mapper.selectPublishedDetailVersionById(id));
        when(firstMapper.selectPublishedDetailById(id)).thenAnswer(invocation -> {
            loading.countDown();
            assertTrue(resume.await(10, TimeUnit.SECONDS));
            return mapper.selectPublishedDetailById(id);
        });
        var firstJob = new PublicActivityDetailWarmupJob(firstMapper, new PublicActivityDetailCacheImpl(redis, json),
                hotspots);
        var secondJob = new PublicActivityDetailWarmupJob(mapper, new PublicActivityDetailCacheImpl(redis, json),
                hotspots);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var firstRun = executor.submit(firstJob::warm);
            try {
                assertTrue(loading.await(10, TimeUnit.SECONDS));
                secondJob.warm();
                assertFalse(redis.hasKey(key));
            } finally {
                resume.countDown();
            }
            firstRun.get(10, TimeUnit.SECONDS);
        }
        assertTrue(redis.hasKey(key));
        assertFalse(redis.hasKey(leaseKey));

        secondJob.warm();
        verify(mapper).selectPublishedDetailById(id);
        assertEquals(100, remaining(detail(id), 5371));
        verify(mapper).selectPublishedDetailById(id);

        assertTrue(redis.expire(key, Duration.ofSeconds(90)));
        secondJob.warm();
        verify(mapper, times(2)).selectPublishedDetailById(id);
        assertTrue(redis.getExpire(key, TimeUnit.SECONDS) > 590);
    }

    @Test
    void hotspotSnapshot_shouldSkipAllDetailSqlUntilExpiryAndHideClosedSessions() throws Exception {
        long id = 1606;
        clearSnapshot(id);
        try {
            JsonNode first = detail(id);
            for (int request = 0; request < 20; request++) {
                assertEquals(first, detail(id));
            }
            verify(mapper).selectPublishedLiveById(eq(id), any());

            var futureReader = new PublicActivityDetailSnapshotImpl(redis, json,
                    hotspots(List.of(id)), transactionManager,
                    Clock.offset(clock, Duration.ofDays(365)));
            assertTrue(futureReader.getOrLoad(id, () -> {
                throw new AssertionError("已缓存的活动不应查库");
            }).sessions().isEmpty());

            String key = snapshotKey(id);
            Long ttl = redis.getExpire(key, TimeUnit.MILLISECONDS);
            assertNotNull(ttl);
            assertTrue(ttl > 0 && ttl <= 5000);
            assertTrue(redis.expire(key, Duration.ofMillis(1)));
            Thread.sleep(15);
            detail(id);
            verify(mapper, times(2)).selectPublishedLiveById(eq(id), any());
        } finally {
            clearSnapshot(id);
        }
    }

    @Test
    void committedReschedule_shouldInvalidateSnapshotAndRejectInflightOldRefill() throws Exception {
        long id = 1606;
        long sessionId = 5371;
        clearSnapshot(id);
        var original = activityService.getPublishedActivityDetail(id);
        var session = original.sessions().stream().filter(row -> row.id() == sessionId).findFirst().orElseThrow();
        var revisedEnd = session.endTime().plusMinutes(5);
        var operator = jdbc.queryForObject("SELECT creator_id FROM activity WHERE id = ?", Long.class, id);
        var request = new UpdateActivitySessionRequest(session.startTime(), revisedEnd, session.bookingStartTime(),
                session.bookingEndTime(), session.locationDetail(), session.capacity(), "验证活动快照失效");

        var tx = new TransactionTemplate(transactionManager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.executeWithoutResult(status -> {
            activitySessionService.updateSession(id, sessionId, request, operator);
            assertTrue(redis.hasKey(snapshotKey(id)));
            status.setRollbackOnly();
        });
        assertTrue(redis.hasKey(snapshotKey(id)));
        clearSnapshot(id);

        var otherInstance = new PublicActivityDetailSnapshotImpl(redis, json,
                hotspots(List.of(id)), transactionManager, clock);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var stale = executor.submit(() -> otherInstance.getOrLoad(id, () -> {
                started.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(exception);
                }
                return original;
            }));
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertTrue(redis.hasKey(snapshotKey(id) + ":lease"));
                activitySessionService.updateSession(id, sessionId, request, operator);
                assertFalse(redis.hasKey(snapshotKey(id) + ":lease"));
                assertEquals(revisedEnd, endTime(activityService.getPublishedActivityDetail(id), sessionId));
            } finally {
                release.countDown();
            }
            stale.get(5, TimeUnit.SECONDS);
            assertEquals(revisedEnd, endTime(json.readValue(redis.opsForValue().get(snapshotKey(id)),
                    PublicActivityDetailResponse.class), sessionId));
        } finally {
            jdbc.update("UPDATE activity_session SET end_time = ? WHERE id = ?", session.endTime(), sessionId);
            clearSnapshot(id);
        }
    }

    private static LocalDateTime endTime(PublicActivityDetailResponse detail, long sessionId) {
        return detail.sessions().stream().filter(row -> row.id() == sessionId).findFirst().orElseThrow().endTime();
    }

    @Test
    void committedCancellation_shouldHideSessionAndActivityImmediatelyAfterEviction() throws Exception {
        long id = 1606;
        long sessionId = 5373;
        clearSnapshot(id);
        try {
            assertTrue(activityService.getPublishedActivityDetail(id).sessions().stream()
                    .anyMatch(row -> row.id() == sessionId));
            activitySessionService.cancelSession(id, sessionId);
            assertFalse(redis.hasKey(snapshotKey(id)));
            assertFalse(activityService.getPublishedActivityDetail(id).sessions().stream()
                    .anyMatch(row -> row.id() == sessionId));
        } finally {
            jdbc.update("UPDATE activity_session SET status = 'SCHEDULED' WHERE id = ?", sessionId);
            clearSnapshot(id);
        }

        // 使用同一个隔离库的连接和真实事务执行活动失效回调，模拟另一台管理实例。
        detail(id);
        var writer = new PublicActivityDetailSnapshotImpl(redis, json,
                hotspots(List.of()), transactionManager, clock);
        var tx = new TransactionTemplate(transactionManager);
        try {
            tx.executeWithoutResult(status -> {
                jdbc.update("UPDATE activity SET status = 'CANCELLED' WHERE id = ?", id);
                writer.evictAfterCommit(id);
            });
            assertFalse(redis.hasKey(snapshotKey(id)));
            mvc.perform(get("/api/activities/{id}", id)).andExpect(status().isNotFound());
        } finally {
            jdbc.update("UPDATE activity SET status = 'PUBLISHED' WHERE id = ?", id);
            clearSnapshot(id);
        }
    }

    private PublicActivityHotspotServiceImpl hotspots(List<Long> ids) {
        return new PublicActivityHotspotServiceImpl(redis, json,
                new PublicActivityDetailWarmupProperties(ids), mapper);
    }

    @Test
    void runtimeHotspotList_shouldBeSharedAndEmptyOverrideShouldStayEmpty() throws Exception {
        long id = 1606;
        String listKey = "localhub:hotspots:activity-details";
        clearSnapshot(id);
        try {
            var admin = hotspots(List.of());
            var reader = hotspots(List.of(id));
            assertEquals(List.of(id), admin.replaceActivityIds(List.of(id, id)));
            assertEquals(List.of(id), reader.activityIds());
            detail(id);
            assertTrue(redis.hasKey(snapshotKey(id)));

            assertEquals(List.of(), admin.replaceActivityIds(List.of()));
            assertEquals(List.of(), reader.activityIds());
            detail(id);
            verify(mapper, times(2)).selectPublishedLiveById(eq(id), any());
        } finally {
            redis.delete(listKey);
            clearSnapshot(id);
        }
    }

    private void clearSnapshot(long id) {
        String key = snapshotKey(id);
        redis.delete(List.of(key, key + ":lease"));
    }

    private static String snapshotKey(long id) {
        return "localhub:cache:activity:{" + id + "}:snapshot";
    }

    private String detailKey(long id) {
        String version = mapper.selectPublishedLiveById(id, LocalDateTime.now(clock)).getFirst().detailVersion();
        return "localhub:cache:activity:{" + id + "}:detail:" + version;
    }

    private JsonNode detail(long id) throws Exception {
        var response = mvc.perform(get("/api/activities/{id}", id))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    private static int remaining(JsonNode detail, long sessionId) {
        for (JsonNode session : detail.path("sessions")) {
            if (session.path("id").asLong() == sessionId) {
                return session.path("remainingCapacity").asInt();
            }
        }
        throw new AssertionError("活动详情缺少场次 " + sessionId);
    }
}
