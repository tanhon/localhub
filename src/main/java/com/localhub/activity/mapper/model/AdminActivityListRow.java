package com.localhub.activity.mapper.model;

import com.localhub.activity.domain.ActivityStatus;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 管理端活动列表的数据库查询结果
 */
@Getter
@Setter
public class AdminActivityListRow {

    private Long id;
    private Long categoryId;
    private String categoryName;
    private Long venueId;
    private String venueName;
    private Long creatorId;
    private String title;
    private String summary;
    private String coverUrl;
    private ActivityStatus status;
    private LocalDateTime publishedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
