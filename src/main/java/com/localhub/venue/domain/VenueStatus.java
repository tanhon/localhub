package com.localhub.venue.domain;

import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * 场馆状态
 */
@Getter
public enum VenueStatus {

    ENABLED("ENABLED"),
    DISABLED("DISABLED");

    /** 写入数据库的状态值 */
    @EnumValue
    private final String databaseValue;

    VenueStatus(String databaseValue) {
        this.databaseValue = databaseValue;
    }

}
