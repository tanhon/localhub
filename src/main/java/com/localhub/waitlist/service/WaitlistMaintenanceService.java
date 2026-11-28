package com.localhub.waitlist.service;

/** 候补终态处理接口，供后台任务和后续业务流程调用，不开放给普通用户随意修改状态 */
public interface WaitlistMaintenanceService {

    int FIRST_BATCH_SIZE = 500;
    int CONTINUATION_BATCH_SIZE = 750;

    /**
     * 按场次当前状态处理一批仍在等待的记录
     *
     * <p>已确认取消标记FAILED，到达截止时间标记EXPIRED
     * <p>临时异常向调用方抛出，由后台任务下次重试
     *
     * @param sessionId 待处理场次ID
     * @param maxRecords 本批更新上限，受单批及本轮剩余额度约束
     * @return 本次更新的候补数量，重复处理或条件不满足时为0
     */
    int settleSession(Long sessionId, int maxRecords);

    /** 单独处理一个场次时使用首批额度。 */
    default int settleSession(Long sessionId) {
        return settleSession(sessionId, FIRST_BATCH_SIZE);
    }
}
