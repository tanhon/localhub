package com.localhub.activitysession.service;

import com.localhub.activitysession.dto.AdminActivitySessionResponse;
import com.localhub.activitysession.dto.CreateActivitySessionRequest;
import com.localhub.activitysession.dto.UpdateActivitySessionRequest;

import java.util.List;

/**
 * 活动场次业务接口
 */
public interface ActivitySessionService {
    /** 修改场次，已发布的重要变更由JWT提供操作人并登记可靠通知 */
    AdminActivitySessionResponse updateSession(
            Long activityId,
            Long sessionId,
            UpdateActivitySessionRequest request,
            Long operatorId
    );

    /**
     * 查询指定活动的全部场次
     *
     * @param activityId 活动ID
     * @return 按开始时间排列的场次列表
     */
    List<AdminActivitySessionResponse> listSessionsForAdmin(Long activityId);

    /**
     * 为未取消的活动创建场次
     *
     * @param activityId 活动ID
     * @param request 创建场次请求
     * @return 创建后的场次数据
     */
    AdminActivitySessionResponse createSession(
            Long activityId,
            CreateActivitySessionRequest request
    );

    /**
     * 物理删除草稿活动下的指定场次
     *
     * @param activityId 活动ID
     * @param sessionId 场次ID
     */
    void deleteDraftSession(
            Long activityId,
            Long sessionId
    );

    /**
     * 完整修改指定活动下的场次
     *
     * @param activityId 活动ID
     * @param sessionId 场次ID
     * @param request 修改场次请求
     * @return 修改后的场次数据
     */
    AdminActivitySessionResponse updateSession(
            Long activityId,
            Long sessionId,
            UpdateActivitySessionRequest request
    );

    /**
     * 取消指定活动下尚未开始的场次
     *
     * @param activityId 活动ID
     * @param sessionId 场次ID
     * @return 取消后的场次数据
     */
    AdminActivitySessionResponse cancelSession(
            Long activityId,
            Long sessionId
    );
}
