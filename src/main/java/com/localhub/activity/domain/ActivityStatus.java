package com.localhub.activity.domain;

import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * 活动在数据库中保存的生命周期状态
 */
@Getter
public enum ActivityStatus {

    DRAFT("DRAFT"),
    PUBLISHED("PUBLISHED"),
    CANCELLED("CANCELLED");

    @EnumValue
    private final String databaseValue;

    ActivityStatus(String databaseValue) {
        this.databaseValue = databaseValue;
    }
}
