package com.localhub.outbox.domain;


import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * Outbox事件的处理状态
 */
@Getter
public enum OutboxEventStatus {

    PENDING("PENDING"),
    DONE("DONE"),
    DEAD("DEAD");

    @EnumValue
    private final String databaseValue;

    OutboxEventStatus(String databaseValue) {
        this.databaseValue = databaseValue;
    }


}
