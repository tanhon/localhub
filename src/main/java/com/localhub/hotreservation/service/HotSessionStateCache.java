package com.localhub.hotreservation.service;

import com.localhub.hotreservation.domain.HotResult;

/** 管理场次准入状态、余量快照和每秒维护限流。 */
public interface HotSessionStateCache {
    /** 五个同槽键均存在且 Redis 状态为 READY 时返回 true。 */
    boolean healthy(long sessionId);

    /**
     * 用加锁取得的 MySQL 余量、候补数量和已提交偏移初始化 Redis。
     * 同代或更旧的初始化请求跳过，避免覆盖已经发生的预占。时间参数为 Unix 毫秒。
     */
    void initialize(long sessionId, long generation, int remaining, long waiting,
                    long bookingStart, long bookingEnd, long start, long balanceSnapshotOffset);

    /** 关闭新登记。已登记的申请保留，等待补发和结算。 */
    void pause(long sessionId);

    /** 删除场次的五个同槽键。由生命周期在满足移除或退役条件后调用。 */
    void remove(long sessionId);

    /** 结算已提交的结果。代次或键不匹配时返回 false，维护留待下轮处理。 */
    boolean settle(HotResult result);

    /** 按 Redis 时钟每秒只允许领取一次维护执行权，返回对应的秒级时间戳；本秒已被领取、已暂停或已切换代次时返回 null。 */
    Long claimMaintain(long sessionId, long generation);
}
