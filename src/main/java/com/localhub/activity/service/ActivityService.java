package com.localhub.activity.service;

import com.localhub.activity.dto.AdminActivityListItemResponse;
import com.localhub.activity.dto.AdminActivityQuery;
import com.localhub.activity.dto.AdminActivityResponse;
import com.localhub.activity.dto.CreateActivityRequest;
import com.localhub.activity.dto.PublicActivityDetailResponse;
import com.localhub.activity.dto.PublicActivityListItemResponse;
import com.localhub.activity.dto.PublicActivityQuery;
import com.localhub.activity.dto.UpdateActivityRequest;
import com.localhub.common.response.PageResponse;

/**
 * 活动业务接口
 */
public interface ActivityService {

    /**
     * 分页查询普通用户可见的已发布活动
     *
     * @param query 公开查询和分页条件
     * @return 活动分页数据
     */
    PageResponse<PublicActivityListItemResponse> listPublishedActivities(
            PublicActivityQuery query);

    /**
     * 根据ID查询普通用户可见的已发布活动详情
     *
     * @param id 活动ID
     * @return 活动、分类、场馆和公开场次
     */
    PublicActivityDetailResponse getPublishedActivityDetail(Long id);

    /**
     * 分页查询管理端活动列表
     *
     * @param query 查询和分页条件
     * @return 活动分页数据
     */
    PageResponse<AdminActivityListItemResponse> listActivitiesForAdmin(
            AdminActivityQuery query);

    /**
     * 创建一个草稿活动
     *
     * @param creatorId 当前登录的创建者ID
     * @param request 创建活动请求
     * @return 创建后的草稿活动
     */
    AdminActivityResponse createDraft(
            Long creatorId,
            CreateActivityRequest request
    );

    /**
     * 根据 ID 查询管理端活动详情
     *
     * @param id 活动ID
     * @return 管理端活动详情
     */
    AdminActivityResponse getActivityForAdmin(Long id);

    /**
     * 主办方查询自己创建的活动详情，非本人创建时抛出 403
     */
    AdminActivityResponse getActivityForOwner(Long id, Long ownerId);

    /**
     * 物理删除草稿活动及其场次
     *
     * @param id 活动ID
     */
    void deleteDraft(Long id);

    /**
     * 主办方物理删除自己创建的草稿活动及其场次
     */
    void deleteDraftForOwner(Long id, Long ownerId);

    /**
     * 按活动状态局部修改允许变更的信息
     *
     * @param id 活动ID
     * @param request 局部修改请求
     * @return 修改后的活动数据
     */
    AdminActivityResponse updateActivity(
            Long id,
            UpdateActivityRequest request
    );

    /** 修改活动，已发布的重要变更由JWT提供操作人并登记可靠通知 */
    AdminActivityResponse updateActivity(
            Long id,
            UpdateActivityRequest request,
            Long operatorId
    );

    /**
     * 主办方修改自己创建的活动，非本人创建时抛出 403
     */
    AdminActivityResponse updateActivityForOwner(
            Long id,
            UpdateActivityRequest request,
            Long ownerId
    );

    /**
     * 发布符合条件的草稿活动
     *
     * @param id 活动ID
     * @return 发布后的活动数据
     */
    AdminActivityResponse publishActivity(Long id);

    /**
     * 主办方发布自己创建的草稿活动
     */
    AdminActivityResponse publishActivityForOwner(Long id, Long ownerId);

    /**
     * 取消已发布活动及其尚未开始的正常场次
     *
     * @param id 活动ID
     * @return 取消后的活动数据
     */
    AdminActivityResponse cancelActivity(Long id);

    /**
     * 主办方取消自己创建的已发布活动
     */
    AdminActivityResponse cancelActivityForOwner(Long id, Long ownerId);

}
