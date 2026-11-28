package com.localhub.activity.mapper.model;

import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 普通用户活动详情的数据库查询结果
 */
@Getter
@Setter
public class PublicActivityDetailRow {

    private Long id;
    private String detailVersion;
    private String title;
    private String summary;
    private String description;
    private String coverUrl;
    private Long categoryId;
    private String categoryName;
    private String categoryIconUrl;
    private Long venueId;
    private String venueName;
    private String city;
    private String district;
    private String address;
    private String venueDescription;
    private String contactPhone;
    private LocalDateTime publishedAt;
}
