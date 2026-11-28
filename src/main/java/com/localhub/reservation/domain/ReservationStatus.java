package com.localhub.reservation.domain;

import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * 预约订单在数据库中保存的状态
 */
@Getter
public enum ReservationStatus {
    CONFIRMED("CONFIRMED"),
    CANCELLED("CANCELLED"),
    COMPLETED("COMPLETED");

    @EnumValue
    private final String databaseValue;

    ReservationStatus(String databaseValue) {
        this.databaseValue = databaseValue;
    }
}
