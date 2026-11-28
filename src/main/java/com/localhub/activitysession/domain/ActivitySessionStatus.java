package com.localhub.activitysession.domain;

import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * 活动场次状态
 */
@Getter
public enum ActivitySessionStatus {

    SCHEDULED("SCHEDULED"),
    CANCELLING("CANCELLING"),
    CANCELLED("CANCELLED");

    /** 写入数据库的状态值 */
    @EnumValue
    private final String databaseValue;

    ActivitySessionStatus(String databaseValue) {
        this.databaseValue = databaseValue;
    }
}
