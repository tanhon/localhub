package com.localhub.user.domain;

import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * 用户账号的启用状态
 */
@Getter
public enum AppUserStatus {

    ENABLED("ENABLED"),
    DISABLED("DISABLED");

    @EnumValue
    private final String databaseValue;

    AppUserStatus(String databaseValue) {
        this.databaseValue = databaseValue;
    }
}
