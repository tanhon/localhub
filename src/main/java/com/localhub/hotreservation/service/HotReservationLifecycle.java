package com.localhub.hotreservation.service;

import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.dto.HotPublishBacklog;

import java.util.List;

/** 预热、暂停屏障、重建和待同步结果的维护入口 */
public interface HotReservationLifecycle {
    List<Long> hotspotSessionIds();

    HotState addHotspot(long sessionId);

    HotState removeHotspot(long sessionId);

    void warmup(long sessionId);

    void tick();

    void pause(long sessionId);

    void resume(long sessionId);

    default HotPublishBacklog publishBacklog(long sessionId) {
        return publishBacklog(sessionId, null);
    }

    HotPublishBacklog publishBacklog(long sessionId, String requestId);
}
