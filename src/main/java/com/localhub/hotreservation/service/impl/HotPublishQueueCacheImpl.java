package com.localhub.hotreservation.service.impl;

import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.service.HotPublishQueueCache;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static com.localhub.hotreservation.service.impl.HotRedisSupport.*;

/** 执行待发队列的确认、补发独占期领取和延后重试脚本，并解析管理端统计。 */
@Service
public class HotPublishQueueCacheImpl implements HotPublishQueueCache {
    private static final DefaultRedisScript<Long> ACCEPTED = loadScript("accepted", Long.class);
    private static final DefaultRedisScript<Long> DEFER_INITIAL_PUBLISH = loadScript("defer-initial-publish", Long.class);
    private static final DefaultRedisScript<List> CLAIM_PUBLISH_RETRY = loadScript("claim-publish-retry", List.class);
    private static final DefaultRedisScript<Long> DEFER_PUBLISH_RETRY = loadScript("defer-publish-retry", Long.class);
    private static final DefaultRedisScript<List> PUBLISH_QUEUE = loadScript("publish-queue", List.class);
    private static final String COUNT_ONLY = "0";
    private static final String INCLUDE_DETAILS = "1";
    private static final int CLAIM_ATTEMPT_INDEX = 1;
    private static final int COUNTS_ONLY_SIZE = 2;
    private static final int DUE_RETRY_COUNT_INDEX = 1;
    private static final int OLDEST_AGE_INDEX = 2;
    private static final int OLDEST_REQUEST_ID_INDEX = 3;
    private static final int OLDEST_RETRY_ATTEMPT_INDEX = 4;

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final HotReservationProperties properties;

    public HotPublishQueueCacheImpl(StringRedisTemplate redis, JsonMapper json, HotReservationProperties properties) {
        this.redis = redis;
        this.json = json;
        this.properties = properties;
    }

    /** 返回待发队列键，供集成测试核对发送独占期和延后重试时间。 */
    public static String publishPendingKey(long sessionId) {
        return HotRedisSupport.publishPendingKey(sessionId);
    }

    @Override
    public void markAccepted(HotCommand command) {
        redis.execute(ACCEPTED, keys(command.sessionId()), Long.toString(command.generation()), command.requestId());
    }

    @Override
    public void deferInitialPublish(HotCommand command) {
        redis.execute(DEFER_INITIAL_PUBLISH, keys(command.sessionId()), Long.toString(command.generation()), command.requestId());
    }

    @Override
    public PublishRetry claimDuePublish(long id, long generation) {
        List<?> claimed = redis.execute(CLAIM_PUBLISH_RETRY, keys(id),
                Long.toString(generation), Long.toString(publishLeaseMs(properties)));
        if (claimed == null || claimed.isEmpty()) return null;
        return new PublishRetry(json.readValue((String) claimed.getFirst(), HotCommand.class),
                (Long) claimed.get(CLAIM_ATTEMPT_INDEX));
    }

    @Override
    public void deferFailedPublish(PublishRetry retry) {
        HotCommand command = retry.command();
        redis.execute(DEFER_PUBLISH_RETRY, keys(command.sessionId()), Long.toString(command.generation()),
                command.requestId(), Long.toString(retry.attempt()));
    }

    @Override
    public Long pendingPublishCount(long id, long generation) {
        List<?> values = redis.execute(PUBLISH_QUEUE, keys(id), Long.toString(generation), COUNT_ONLY);
        return values == null || values.isEmpty() ? null : (Long) values.getFirst();
    }

    @Override
    public PublishQueueStats pendingPublishStats(long id, long generation) {
        List<?> values = redis.execute(PUBLISH_QUEUE, keys(id), Long.toString(generation), INCLUDE_DETAILS);
        return parsePublishQueueStats(values);
    }

    /** Lua 的空数组表示队列缺失，两项表示只定位到了总数和到期数，其余情况带最早申请。 */
    private PublishQueueStats parsePublishQueueStats(List<?> values) {
        if (values == null || values.isEmpty()) return null;

        long pendingCount = (Long) values.getFirst();
        long dueRetryCount = (Long) values.get(DUE_RETRY_COUNT_INDEX);
        if (values.size() == COUNTS_ONLY_SIZE)
            return new PublishQueueStats(pendingCount, null, null, null, dueRetryCount);

        Long retryAttempts = parseNonNegativeLong((String) values.get(OLDEST_RETRY_ATTEMPT_INDEX));
        return new PublishQueueStats(pendingCount, (Long) values.get(OLDEST_AGE_INDEX),
                (String) values.get(OLDEST_REQUEST_ID_INDEX), retryAttempts, dueRetryCount);
    }

    /** 负值或无法解析的重试计数记为空，申请号和等待时间仍可用于诊断。 */
    private static Long parseNonNegativeLong(String value) {
        try {
            long count = Long.parseLong(value);
            return count >= 0 ? count : null;
        } catch (NumberFormatException malformed) {
            return null;
        }
    }
}
