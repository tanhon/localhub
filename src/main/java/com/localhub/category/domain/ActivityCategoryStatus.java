package com.localhub.category.domain;

import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * 活动分类状态
 */
@Getter
public enum ActivityCategoryStatus {

    ENABLED("ENABLED"),
    DISABLED("DISABLED");

    @EnumValue
    private final String databaseValue;

    ActivityCategoryStatus(String databaseValue) {
        this.databaseValue = databaseValue;
    }

}
