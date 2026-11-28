package com.localhub.category.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 活动分类数据库实体
 */
@Getter
@Setter
@NoArgsConstructor
@TableName("activity_category")
public class ActivityCategory {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String name;

    private String iconUrl;

    private Integer sortOrder;

    private ActivityCategoryStatus status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
