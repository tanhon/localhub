package com.localhub.activitychange.domain;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 变更前或变更后的安排快照，不作为订单下单快照
 *
 * @param title 活动名称
 * @param venue 场馆信息
 * @param sessions 本次涉及的场次安排
 */
public record ActivityChangeSnapshot(
        String title,
        VenueInfo venue,
        List<SessionInfo> sessions
) {
    public ActivityChangeSnapshot {
        sessions = List.copyOf(sessions);
    }

    /** 场馆在变更时的名称和地址，不在消费时重新拼接 */
    public record VenueInfo(
            Long id,
            String name,
            String city,
            String district,
            String address
    ) {}

    /** 场次在变更时的举办安排，不包含可变的预约人数 */
    public record SessionInfo(
            Long id,
            LocalDateTime startTime,
            LocalDateTime endTime,
            String locationDetail
    ) {}
}
