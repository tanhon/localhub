package com.localhub.category.service;

import com.localhub.category.dto.ActivityCategoryResponse;

import java.util.List;
import java.util.function.Supplier;

/** 读取公开分类列表缓存并在分类变更后使其失效。 */
public interface PublicCategoryCache {

    /**
     * 读取分类缓存，未命中时查库，缓存版本未变才回填。
     *
     * @param loadCategories 公开分类列表查询
     * @return 当前公开分类列表
     */
    List<ActivityCategoryResponse> getOrLoad(Supplier<List<ActivityCategoryResponse>> loadCategories);

    /** 登记当前写事务的提交回调，提交后原子推进版本并删除旧列表。 */
    void evictAfterCommit();
}
