package com.localhub.hotreservation.service.impl;

import com.localhub.common.exception.ErrorCode;
import com.localhub.hotreservation.config.HotReservationProperties;
import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.dto.HotCommandRequest;
import com.localhub.hotreservation.exception.HotAdmissionRejectedException;
import com.localhub.hotreservation.service.HotAdmissionCache;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import static com.localhub.hotreservation.service.impl.HotRedisSupport.*;

/** 把用户提交转换为 Lua 准入请求，并读取尚未结算的临时命令。 */
@Service
public class HotAdmissionCacheImpl implements HotAdmissionCache {
    private static final DefaultRedisScript<String> ADMIT = loadScript("admit", String.class);
    private static final String NEW_PREFIX = "NEW:";
    private static final String EXISTING_PREFIX = "EXISTING:";
    private static final String SETTLED = "SETTLED";
    private static final String GENERATION_CHANGED = "GENERATION_CHANGED";

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final HotReservationProperties properties;

    public HotAdmissionCacheImpl(StringRedisTemplate redis, JsonMapper json, HotReservationProperties properties) {
        this.redis = redis;
        this.json = json;
        this.properties = properties;
    }

    @Override
    public Admission admit(long id, long user, long authVersion, HotCommandRequest request,
                           boolean allowNew, long expectedGeneration) {
        String raw = redis.execute(ADMIT, keys(id),
                request.requestId(), Long.toString(user), request.type().name(),
                request.targetId() == null ? "" : request.targetId().toString(), Long.toString(id),
                Long.toString(properties.getPublishWindowMs()), Integer.toString(properties.getMaxPending()),
                allowNew ? "1" : "0", Long.toString(authVersion), Long.toString(expectedGeneration),
                Long.toString(publishLeaseMs(properties)));
        return parseAdmission(raw);
    }

    /** 只有新旧命令分支携带 JSON；已结算和代次变化标记交给提交服务重查 MySQL。 */
    private Admission parseAdmission(String raw) {
        if (SETTLED.equals(raw)) return new Admission(AdmissionStatus.SETTLED, null);
        if (GENERATION_CHANGED.equals(raw)) return new Admission(AdmissionStatus.GENERATION_CHANGED, null);
        if (raw != null && raw.startsWith(NEW_PREFIX))
            return new Admission(AdmissionStatus.NEW, json.readValue(raw.substring(NEW_PREFIX.length()), HotCommand.class));
        if (raw != null && raw.startsWith(EXISTING_PREFIX))
            return new Admission(AdmissionStatus.EXISTING, json.readValue(raw.substring(EXISTING_PREFIX.length()), HotCommand.class));

        throw new HotAdmissionRejectedException(
                "UNAVAILABLE".equals(raw) || "BUSY".equals(raw) ? ErrorCode.SERVICE_UNAVAILABLE : ErrorCode.CONFLICT,
                raw);
    }

    @Override
    public HotCommand command(long id, String request) {
        Object value = redis.opsForHash().get(requestsKey(id), "cmd:" + request);
        return value == null || SETTLED.equals(value) ? null : json.readValue(value.toString(), HotCommand.class);
    }

    @Override
    public boolean accepted(long id, String request) {
        return Boolean.TRUE.equals(redis.opsForHash().hasKey(requestsKey(id), "accepted:" + request));
    }
}
