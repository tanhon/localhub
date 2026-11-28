package com.localhub.waitlist.service;

import com.localhub.waitlist.dto.CreateWaitlistRequest;
import com.localhub.waitlist.dto.WaitlistResponse;
import com.localhub.waitlist.dto.WaitlistQuery;
import com.localhub.waitlist.dto.WaitlistListItemResponse;
import com.localhub.common.response.PageResponse;

/** 候补业务接口 */
public interface WaitlistService {

    /**
     * 分页查看当前用户的候补历史
     *
     * @param userId 当前用户ID
     * @param query 状态和分页条件
     * @return 分页结果，无数据时records为空列表
     */
    PageResponse<WaitlistListItemResponse> listWaitlists(Long userId, WaitlistQuery query);

    /**
     * 主动退出自己的等待队列，保留历史且不改变名额
     *
     * @param userId 当前用户ID
     * @param entryId 候补ID
     * @param authVersion 已验签令牌中的账号版本
     * @return 状态为CANCELLED并记录处理时间的候补
     */
    WaitlistResponse cancel(Long userId, Long entryId, String authVersion);
    /**
     * 为当前用户登记候补，校验和写入在同一场次锁及事务内完成
     *
     * @param userId 调用方提供的可信用户ID，HTTP入口从已验证的JWT中取得
     * @param request 候补申请
     * @param authVersion 已验签令牌中的账号版本
     * @return 新增的WAITING记录，不扣名额、不创建预约订单
     */
    WaitlistResponse apply(Long userId, CreateWaitlistRequest request, String authVersion);
}
