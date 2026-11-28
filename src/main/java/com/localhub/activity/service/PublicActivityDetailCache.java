package com.localhub.activity.service;

import com.localhub.activity.mapper.model.PublicActivityDetailRow;

import java.util.function.Supplier;

/** 按数据库版本缓存公开活动的展示资料。 */
public interface PublicActivityDetailCache {

    /**
     * 读取指定版本的资料，未命中时查库，同版本才回填。
     *
     * @param activityId 活动 ID
     * @param version 读取到的数据库版本
     * @param load 完整展示资料查询
     * @return 展示资料，查询不到时返回 null
     */
    PublicActivityDetailRow getOrLoad(long activityId, String version, Supplier<PublicActivityDetailRow> load);

    /**
     * 缓存缺失或临近过期时尝试预热，由取得租约的实例回填。
     *
     * @param activityId 活动 ID
     * @param version 本轮从数据库读取的资料版本
     * @param load 完整展示资料查询
     */
    void warmIfNeeded(long activityId, String version, Supplier<PublicActivityDetailRow> load);
}
