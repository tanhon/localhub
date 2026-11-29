package com.localhub.hotreservation.service;

import com.localhub.hotreservation.domain.HotState;

import java.util.List;

/**
 *  热点名单、预热、暂停和恢复入口
 */
public interface HotSessionLifecycleService {
    /** 按场次 ID 返回持久名单与从未登记过的配置场次，已移除记录阻止配置回填。 */
    List<Long> hotspotSessionIds();

    /** 在管理侧排他锁内登记可预约的已发布场次。重新启用停用场次时递增代次。 */
    HotState addHotspot(long sessionId);

    /** 按当前阶段启动排空或直接停用，返回写入之后的持久状态。 */
    HotState removeHotspot(long sessionId);

    /** 开关启用后接入日志，按加锁取得的快照初始化当前代 Redis，并推进准入阶段。 */
    void warmup(long sessionId);

    /** READY 场次关闭新登记并登记正常排空屏障。控制行缺失时报告不存在。 */
    void pause(long sessionId);

    /** 排空完成后提交新代次，再在原事务结束后预热。Redis 报告上一代仍有待发时拒绝恢复。 */
    void resume(long sessionId);
}
