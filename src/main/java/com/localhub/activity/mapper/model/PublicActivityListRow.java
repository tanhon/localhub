package com.localhub.activity.mapper.model;

import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 普通用户活动列表的数据库查询结果
 */
@Getter
@Setter
public class PublicActivityListRow {

    private Long id;
    private String title;
    private String summary;
    private String coverUrl;
    private Long categoryId;
    private String categoryName;
    private Long venueId;
    private String venueName;
    private String city;
    private String district;
    private String address;
    private LocalDateTime nextSessionStartTime;
    private boolean hasHotSession;
}
