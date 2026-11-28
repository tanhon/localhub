package com.localhub.category.service.impl;

import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.category.dto.UpdateActivityCategoryRequest;
import com.localhub.category.mapper.ActivityCategoryMapper;
import com.localhub.category.service.ActivityCategoryService;
import com.localhub.user.domain.SystemRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用真实 MySQL 与专用 Redis Cluster 验证公开列表和管理端写入。 */
@Tag("integration")
@ActiveProfiles("local")
@EnabledIfSystemProperty(named = "localhub.test.redis.isolated", matches = "true")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(properties = {
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false"
})
class ActivityCategoryCacheIT {

    private static final String KEY = "localhub:cache:categories";
    private static final String VERSION_KEY = "{localhub:cache:categories}:version";
    private static final int SAMPLE_COUNT = 12;
    private static final String JWT_SECRET = Base64.getEncoder().encodeToString(SecureRandom.getSeed(32));

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private StringRedisTemplate redis;
    @Autowired private JsonMapper json;
    @Autowired private JwtTokenIssuer issuer;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ActivityCategoryService categories;
    @Autowired private SqlSessionTemplate sqlSession;
    @MockitoSpyBean private ActivityCategoryMapper mapper;

    private final String originalName = "缓存测试-" + UUID.randomUUID();
    private final String updatedName = "已修改-" + originalName;
    private final String adminEmail = "category-it+" + UUID.randomUUID() + "@example.com";
    private boolean adminCreated;
    private boolean redisUsed;
    private boolean fixtureCreated;

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("localhub.jwt.secret-base64", () -> JWT_SECRET);
    }

    @AfterEach
    void cleanFixtures() {
        try {
            if (adminCreated) {
                jdbc.update("DELETE FROM app_user WHERE email = ?", adminEmail);
            }
            if (fixtureCreated) {
                jdbc.update("DELETE FROM activity_category WHERE name IN (?, ?)", originalName, updatedName);
            }
        } finally {
            if (redisUsed) {
                redis.delete(List.of(KEY, VERSION_KEY));
            }
        }
    }

    @Test
    void publicList_shouldQueryOnceOnMissAndReuseTheResponseOnHit() throws Exception {
        try (var cluster = Objects.requireNonNull(redis.getConnectionFactory()).getClusterConnection()) {
            assertEquals(
                    cluster.clusterGetSlotForKey(KEY.getBytes(StandardCharsets.UTF_8)),
                    cluster.clusterGetSlotForKey(VERSION_KEY.getBytes(StandardCharsets.UTF_8))
            );
        }
        resetCache();
        for (int i = 0; i < 3; i++) {
            redis.delete(KEY);
            publicList();
            publicList();
        }
        clearInvocations(mapper);
        long[] cold = new long[SAMPLE_COUNT];
        long[] warm = new long[SAMPLE_COUNT];

        for (int i = 0; i < SAMPLE_COUNT; i++) {
            redis.delete(KEY);
            long start = System.nanoTime();
            JsonNode fromDatabase = publicList();
            cold[i] = System.nanoTime() - start;
            verify(mapper, times(i + 1)).selectList(any());

            start = System.nanoTime();
            JsonNode fromCache = publicList();
            warm[i] = System.nanoTime() - start;
            verify(mapper, times(i + 1)).selectList(any());
            assertEquals(fromDatabase, fromCache);
        }

        Long ttl = redis.getExpire(KEY, TimeUnit.MILLISECONDS);
        assertTrue(
                ttl != null && ttl > TimeUnit.MINUTES.toMillis(9) && ttl <= TimeUnit.MINUTES.toMillis(10),
                () -> "新写入的分类缓存应接近 10 分钟 TTL，实际为 " + ttl + " ms"
        );
        System.out.printf("Category cache baseline, %d pairs, median MockMvc time: cold=%.2f ms, hit=%.2f ms%n",
                SAMPLE_COUNT, medianMilliseconds(cold), medianMilliseconds(warm));
    }

    @Test
    void adminWrites_shouldEvictAfterEachSuccessfulCommit() throws Exception {
        resetCache();
        publicList();
        String bearer = adminBearer();

        long id = createCategory(bearer);
        assertCacheAbsent();
        assertTrue(contains(publicList(), originalName));

        mvc.perform(put("/api/admin/categories/{id}", id)
                        .header(HttpHeaders.AUTHORIZATION, bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(categoryBody(updatedName)))
                .andExpect(status().isOk());
        assertCacheAbsent();
        JsonNode afterUpdate = publicList();
        assertFalse(contains(afterUpdate, originalName));
        assertTrue(contains(afterUpdate, updatedName));

        mvc.perform(delete("/api/admin/categories/{id}", id).header(HttpHeaders.AUTHORIZATION, bearer))
                .andExpect(status().isOk());
        assertCacheAbsent();
        assertFalse(contains(publicList(), updatedName));
    }

    @Test
    void readerThatQueriedBeforeCommit_shouldNotRefillAfterInvalidation() throws Exception {
        resetCache();
        String bearer = adminBearer();
        long id = createCategory(bearer);
        CountDownLatch oldRowsRead = new CountDownLatch(1);
        CountDownLatch allowRefill = new CountDownLatch(1);
        ActivityCategoryMapper realMapper = sqlSession.getMapper(ActivityCategoryMapper.class);
        doAnswer(invocation -> {
            var rows = realMapper.selectList(invocation.getArgument(0));
            oldRowsRead.countDown();
            assertTrue(allowRefill.await(10, TimeUnit.SECONDS), "等待管理员提交超时");
            return rows;
        }).when(mapper).selectList(any());

        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                var oldRequest = executor.submit(this::publicList);
                assertTrue(oldRowsRead.await(10, TimeUnit.SECONDS), "请求 A 未读到旧列表");

                mvc.perform(delete("/api/admin/categories/{id}", id).header(HttpHeaders.AUTHORIZATION, bearer))
                        .andExpect(status().isOk());
                assertCacheAbsent();
                allowRefill.countDown();

                assertTrue(contains(oldRequest.get(10, TimeUnit.SECONDS), originalName));
                assertCacheAbsent();
                JsonNode current = publicList();
                assertFalse(contains(current, originalName));
                assertEquals(current, json.readTree(redis.opsForValue().get(KEY)));
            } finally {
                allowRefill.countDown();
            }
        }
    }

    @Test
    void rollback_shouldKeepTheSharedListAndAvoidPublishingUncommittedData() throws Exception {
        resetCache();
        long id = createCategory(adminBearer());
        JsonNode before = publicList();
        String cachedBefore = redis.opsForValue().get(KEY);

        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            categories.updateCategory(id, new UpdateActivityCategoryRequest(updatedName, null, 20));
            assertEquals(cachedBefore, redis.opsForValue().get(KEY));
            assertTrue(categories.listEnabledCategories().stream().anyMatch(item -> updatedName.equals(item.name())));
            assertEquals(cachedBefore, redis.opsForValue().get(KEY));
            transaction.setRollbackOnly();
        });

        assertEquals(cachedBefore, redis.opsForValue().get(KEY));
        assertEquals(before, publicList());
    }

    @Test
    void malformedValue_shouldLoadFromMySqlAndReplaceTheCache() throws Exception {
        resetCache();
        JsonNode expected = publicList();
        redis.opsForValue().set(KEY, "{");
        clearInvocations(mapper);

        assertEquals(expected, publicList());
        verify(mapper).selectList(any());
        assertEquals(expected, json.readTree(redis.opsForValue().get(KEY)));
    }

    @Test
    @EnabledIfSystemProperty(named = "localhub.test.redis.unavailable", matches = "true")
    void unavailableCluster_shouldStillServePublicCategoriesFromMySql() throws Exception {
        clearInvocations(mapper);
        assertTrue(publicList().isArray());
        verify(mapper).selectList(any());
    }

    private void resetCache() {
        redisUsed = true;
        redis.delete(List.of(KEY, VERSION_KEY));
    }

    private void assertCacheAbsent() {
        assertEquals(Boolean.FALSE, redis.hasKey(KEY));
    }

    private long createCategory(String bearer) throws Exception {
        fixtureCreated = true;
        var response = mvc.perform(post("/api/admin/categories")
                        .header(HttpHeaders.AUTHORIZATION, bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(categoryBody(originalName)))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data").path("id").asLong();
    }

    private String categoryBody(String name) {
        return json.writeValueAsString(Map.of("name", name, "sortOrder", 20));
    }

    private String adminBearer() {
        jdbc.update("""
                INSERT INTO app_user (email, display_name, password_hash, system_role)
                VALUES (?, ?, 'test-fixture', 'ADMIN')
                """, adminEmail, "分类管理员-" + UUID.randomUUID());
        adminCreated = true;
        long id = jdbc.queryForObject("SELECT id FROM app_user WHERE email = ?", Long.class, adminEmail);
        return "Bearer " + issuer.issueAccessToken(id, SystemRole.ADMIN, 0L).getTokenValue();
    }

    private JsonNode publicList() throws Exception {
        var response = mvc.perform(get("/api/categories"))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    private static boolean contains(JsonNode list, String name) {
        for (JsonNode item : list) {
            if (name.equals(item.path("name").asString())) {
                return true;
            }
        }
        return false;
    }

    private static double medianMilliseconds(long[] times) {
        Arrays.sort(times);
        int middle = times.length / 2;
        return (times[middle - 1] + times[middle]) / 2_000_000.0;
    }
}
