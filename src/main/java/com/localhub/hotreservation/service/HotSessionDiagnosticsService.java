package com.localhub.hotreservation.service;

import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.dto.AdminHotSessionSummary;
import com.localhub.hotreservation.dto.HotPublishBacklog;

import java.util.List;

/** 查询热点场次状态及发布、消费和结算积压。 */
public interface HotSessionDiagnosticsService {
    /** 汇总列出全部活跃及排空中的热点场次。 */
    List<AdminHotSessionSummary> listHotSessionSummaries();

    /** 读取持久控制行。尚未登记时返回 null。 */
    HotState findState(long sessionId);

    /** 读取持久控制行。尚未登记时抛出 NOT_FOUND 业务异常。 */
    HotState getRequiredState(long sessionId);

    /** 查询场次的 Redis 待发、Stream 消费和 MySQL 待结算积压。 */
    HotPublishBacklog publishBacklog(long sessionId);

    /** 额外查询指定申请号。申请号为空时只聚合场次指标，控制行缺失时报告不存在。 */
    HotPublishBacklog publishBacklog(long sessionId, String requestId);
}
