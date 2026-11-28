package com.localhub.waitlist.domain;

import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/** 候补记录状态，与waitlist_entry表的状态约束一致 */
@Getter
public enum WaitlistStatus {
    WAITING("WAITING"),
    SUCCESS("SUCCESS"),
    FAILED("FAILED"),
    CANCELLED("CANCELLED"),
    EXPIRED("EXPIRED");

    @EnumValue
    private final String databaseValue;

    WaitlistStatus(String databaseValue) {
        this.databaseValue = databaseValue;
    }
}
