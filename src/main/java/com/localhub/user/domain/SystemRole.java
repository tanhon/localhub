package com.localhub.user.domain;

import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * 用户的系统角色
 */
@Getter
public enum SystemRole {

    USER("USER"),
    ORGANIZER("ORGANIZER"),
    ADMIN("ADMIN");

    @EnumValue
    private final String databaseValue;

    SystemRole(String databaseValue) {
        this.databaseValue = databaseValue;
    }
}
