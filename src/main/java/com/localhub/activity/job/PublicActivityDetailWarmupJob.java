package com.localhub.activity.job;

import com.localhub.activity.mapper.ActivityMapper;
import com.localhub.activity.service.PublicActivityDetailCache;
import com.localhub.activity.service.PublicActivityHotspotService;
import com.localhub.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.core.JacksonException;

import java.util.List;

/**
 *  定期补齐或提前刷新指定活动的公开展示资料
 */
public class PublicActivityDetailWarmupJob {

    private static final Logger log = LoggerFactory.getLogger(PublicActivityDetailWarmupJob.class);

    private final ActivityMapper mapper;
    private final PublicActivityDetailCache cache;
    private final PublicActivityHotspotService hotspots;

    public PublicActivityDetailWarmupJob(
            ActivityMapper mapper,
            PublicActivityDetailCache cache,
            PublicActivityHotspotService hotspots
    ) {
        this.mapper = mapper;
        this.cache = cache;
        this.hotspots = hotspots;
    }

    /**
     * 首轮在应用启动后运行，随后按间隔检查配置中的活动
     */
    @Scheduled(initialDelay = 1000, fixedDelayString = "${localhub.activity.detail-warmup.interval-ms:60000}")
    public void warm() {
        List<Long> ids;
        try {
            ids = hotspots.activityIds();
        } catch (BusinessException unavailable) {
            log.warn("活动详情预热暂时无法读取热点名单");
            return;
        }
        for (Long id : ids) {
            try {
                String version = mapper.selectPublishedDetailVersionById(id);

                if (version != null) {
                    cache.warmIfNeeded(id, version, () -> mapper.selectPublishedDetailById(id));
                }
            } catch (DataAccessException | JacksonException exception) {
                log.warn("活动详情预热失败，活动 ID：{}", id, exception);
            }
        }
    }
}
