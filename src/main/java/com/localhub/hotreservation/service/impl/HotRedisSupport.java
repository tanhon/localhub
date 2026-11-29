package com.localhub.hotreservation.service.impl;

import com.localhub.hotreservation.config.HotReservationProperties;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;

/** 统一热点 Redis 的同槽键顺序、脚本加载和发送独占期时长。 */
final class HotRedisSupport {
    private static final String STATE = "state";
    private static final String REQUESTS = "requests";
    private static final String USERS = "users";
    private static final String PUBLISH_PENDING = "publish-pending";
    private static final String INFLIGHT = "inflight";
    private static final long PUBLISH_RETRY_LEASE_MARGIN_MS = 250;

    private HotRedisSupport() {}

    /** 五个键共享场次哈希标签（落到 Redis Cluster 同一槽位），顺序对应 Lua 的 KEYS。 */
    static List<String> keys(long sessionId) {
        String prefix = keyPrefix(sessionId);
        return List.of(prefix + STATE, prefix + REQUESTS, prefix + USERS, prefix + PUBLISH_PENDING, prefix + INFLIGHT);
    }

    /** 准入状态、余量快照和每秒维护限流时间戳所在的哈希键。 */
    static String stateKey(long sessionId) {
        return keyPrefix(sessionId) + STATE;
    }

    /** 原命令、确认标记和补发尝试次数所在的哈希键。 */
    static String requestsKey(long sessionId) {
        return keyPrefix(sessionId) + REQUESTS;
    }

    /** 按下次可发布时间排序的有序集合键。 */
    static String publishPendingKey(long sessionId) {
        return keyPrefix(sessionId) + PUBLISH_PENDING;
    }

    /** 从场次哈希标签构造同槽键前缀。 */
    private static String keyPrefix(long sessionId) {
        return "localhub:reservation:{" + sessionId + "}:";
    }

    /** 从 classpath 加载约定的 Lua 文件，并声明其 Redis 返回类型。 */
    static <T> DefaultRedisScript<T> loadScript(String name, Class<T> resultType) {
        var script = new DefaultRedisScript<T>();
        script.setLocation(new ClassPathResource("lua/hot-reservation-" + name + ".lua"));
        script.setResultType(resultType);
        return script;
    }

    /** 首次发布与补发领取共用的发送独占期（覆盖入队和等待确认两个超时窗口，并留 250 毫秒余量），避免多实例同时重发。 */
    static long publishLeaseMs(HotReservationProperties properties) {
        return 2 * properties.getConfirmTimeoutMs() + PUBLISH_RETRY_LEASE_MARGIN_MS;
    }
}
