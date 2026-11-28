package com.localhub.notification.mapper;


import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.notification.domain.Notification;
import com.localhub.notification.dto.NotificationQuery;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.springframework.web.service.annotation.PatchExchange;

import java.time.LocalDateTime;
import java.util.List;

/**
 *  站内通知数据访问接口
 *
 */
@Mapper
public interface NotificationMapper extends BaseMapper<Notification> {

    /**
     * 统计当前用户符合条件的通知数量
     *
     * @param userId 当前用户ID
     * @param query 已读状态与分页条件
     * @return  符合条件的通知总数
     */
    long countForUser(
            @Param("userId") Long userId,
            @Param("query") NotificationQuery query
    );

    /**
     * 查询当前用户的一页通知，不修改已读状态
     *
     * @param userId 当前用户ID
     * @param query 已读状态与分页条件
     * @param offset 当前页的起始偏移量
     * @return 当前页的通知
     */
    List<Notification> selectPageForUser(
            @Param("userId") Long userId,
            @Param("query") NotificationQuery query,
            @Param("offset") long offset
    );

    /**
     * 统计当前用户的未读通知数量
     *
     * @param userId 当前用户ID
     * @return 未读通知数量
     */
    long countUnreadForUser(@Param("userId") Long userId);

    /**
     * 将本人的未读通知标记为已读，已读记录不重复更新
     *
     * @param userId 当前用户ID
     * @param notificationId 通知ID
     * @param now 本次标记时间
     * @return 实际更新行数，成功更新为1，否则为0
     */
    int markOwnedUnreadAsRead(
            @Param("userId") Long userId,
            @Param("notificationId") Long notificationId,
            @Param("now") LocalDateTime now
    );

    /**
     * 查询属于当前用户的通知，用于区分已读与不存在
     *
     * @param userId 当前用户ID
     * @param notificationId 通知ID
     * @return 本人的通知，不存在或不属于本人时为null
     */
    Notification selectOwnedById(
            @Param("userId") Long userId,
            @Param("notificationId") Long notificationId
    );



}
