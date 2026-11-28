package com.localhub.activity.dto;

import com.localhub.activitysession.dto.PublicActivitySessionResponse;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 普通用户查看的活动详情
 *
 * @param id 活动ID
 * @param title 活动标题
 * @param summary 活动简介
 * @param description 活动详细介绍
 * @param coverUrl 封面地址
 * @param categoryId 分类ID
 * @param categoryName 分类名称
 * @param categoryIconUrl 分类图标地址
 * @param venueId 场馆ID
 * @param venueName 场馆名称
 * @param city 城市
 * @param district 区县
 * @param address 详细地址
 * @param venueDescription 场馆介绍
 * @param contactPhone 场馆联系电话
 * @param publishedAt 活动发布时间
 * @param sessions 尚未开始且预约尚未截止的正常场次
 */
public record PublicActivityDetailResponse(
        Long id,
        String title,
        String summary,
        String description,
        String coverUrl,
        Long categoryId,
        String categoryName,
        String categoryIconUrl,
        Long venueId,
        String venueName,
        String city,
        String district,
        String address,
        String venueDescription,
        String contactPhone,
        LocalDateTime publishedAt,
        List<PublicActivitySessionResponse> sessions
) {

    /**
     * 按当前时间移除快照中已经开始或截止预约的场次
     *
     * @param now 本次读取的时间
     * @return 场次仍可展示的活动详情
     */
    public PublicActivityDetailResponse withSessionsVisibleAt(LocalDateTime now) {
        List<PublicActivitySessionResponse> visible = sessions.stream()
                .filter(session -> session.startTime().isAfter(now) && session.bookingEndTime().isAfter(now))
                .toList();

        if (visible.size() == sessions.size()) {
            return this;
        }

        return new PublicActivityDetailResponse(id, title, summary, description, coverUrl,
                categoryId, categoryName, categoryIconUrl, venueId, venueName, city, district,
                address, venueDescription, contactPhone, publishedAt, visible);
    }

}
