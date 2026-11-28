package com.localhub.activity.service;

import com.localhub.activity.dto.PublicActivityDetailResponse;

import java.util.function.Supplier;

/** 读取热点活动的短时详情快照，并在管理操作提交后失效。 */
public interface PublicActivityDetailSnapshot {

    /**
     * 读取热点快照，未命中或未配置为热点时执行详情查询。
     *
     * @param activityId 活动 ID
     * @param load 现有公开详情查询
     * @return 公开活动详情
     */
    PublicActivityDetailResponse getOrLoad(long activityId, Supplier<PublicActivityDetailResponse> load);

    /**
     * 登记当前写事务的提交回调，提交后撤销快照和在途回填。
     *
     * @param activityId 发生变更的活动 ID
     */
    void evictAfterCommit(long activityId);
}
