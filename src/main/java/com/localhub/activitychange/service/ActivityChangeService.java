package com.localhub.activitychange.service;

import com.localhub.activity.domain.Activity;
import com.localhub.activitychange.domain.ActivityChangeSnapshot;
import com.localhub.activitysession.domain.ActivitySession;

import java.time.LocalDateTime;
import java.util.List;

/** 在业务事务内保存变更事实，并固定本次需要通知的接收人 */
public interface ActivityChangeService {
    /** 取得已加锁场次及活动对应的展示快照 */
    ActivityChangeSnapshot snapshot(
            Activity activity,
            List<ActivitySession> sessions
    );

    /** 取得锁后筛选接收人，now使用项目业务时区 */
    List<Long> recipients(
            Long activityId,
            Long sessionId,
            LocalDateTime now
    );

    /**
     * 追加不可变记录及每位接收人的事件，必须与安排更新共用事务
     *
     * @param activityId 活动ID
     * @param sessionId 单场次变更ID，活动级变更为null
     * @param operatorId 从JWT取得的操作人
     * @param reason 本次变更原因
     * @param fields 实际变更字段
     * @param before 修改前快照
     * @param after 修改后快照
     * @param recipients 在变更时固定的接收人
     */
    void record(
            Long activityId,
            Long sessionId,
            Long operatorId,
            String reason,
            List<String> fields,
            ActivityChangeSnapshot before,
            ActivityChangeSnapshot after,
            List<Long> recipients
    );
}
