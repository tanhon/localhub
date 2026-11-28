package com.localhub.activity.service.impl;

import com.localhub.activity.config.PublicActivityDetailWarmupProperties;
import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activity.service.PublicActivityHotspotService;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

/** Redis 中的整份名单覆盖启动配置，空数组表示已明确清空。 */
@Service
public class PublicActivityHotspotServiceImpl implements PublicActivityHotspotService {
    private static final String KEY = "localhub:hotspots:activity-details";
    private static final TypeReference<List<Long>> IDS_TYPE = new TypeReference<>() {};

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final PublicActivityDetailWarmupProperties properties;
    private final ActivityMapper activityMapper;

    public PublicActivityHotspotServiceImpl(StringRedisTemplate redis, JsonMapper json,
            PublicActivityDetailWarmupProperties properties, ActivityMapper activityMapper) {
        this.redis = redis;
        this.json = json;
        this.properties = properties;
        this.activityMapper = activityMapper;
    }

    @Override
    public List<Long> activityIds() {
        try {
            String value = redis.opsForValue().get(KEY);
            return value == null ? properties.activityIds() : json.readValue(value, IDS_TYPE);
        } catch (DataAccessException | JacksonException e) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "活动热点名单暂不可用", e);
        }
    }

    @Override
    public List<Long> replaceActivityIds(List<Long> ids) {
        List<Long> distinct = ids.stream().distinct().toList();
        if (!distinct.isEmpty() && activityMapper.selectByIds(distinct).size() != distinct.size()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "名单中存在无效活动 ID");
        }
        try {
            redis.opsForValue().set(KEY, json.writeValueAsString(distinct));
            return distinct;
        } catch (DataAccessException e) {
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "活动热点名单暂不可用", e);
        }
    }
}
