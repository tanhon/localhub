package com.localhub.user.domain;

import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * 用户的系统角色，角色声明不等于已经完成接口权限控制
 */
@Getter
public enum SystemRole {

    USER("USER"),
    ADMIN("ADMIN");

    @EnumValue
    private final String databaseValue;

    SystemRole(String databaseValue) {
        this.databaseValue = databaseValue;
    }
}
