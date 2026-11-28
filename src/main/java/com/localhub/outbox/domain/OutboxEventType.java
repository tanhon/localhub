package com.localhub.outbox.domain;

import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * Outbox事件类型，用于区分本地通知与候补分配消息
 */
@Getter
public enum OutboxEventType {

    RESERVATION_CONFIRMED("RESERVATION_CONFIRMED"),
    WAITLIST_SUCCESS("WAITLIST_SUCCESS"),
    ACTIVITY_CHANGED("ACTIVITY_CHANGED"),
    /** 提示场次可能有空余名额，消费者仍须重查场次资格与容量 */
    WAITLIST_CAPACITY_AVAILABLE("WAITLIST_CAPACITY_AVAILABLE");

    @EnumValue
    private final String databaseValue;

    OutboxEventType(String databaseValue) {
        this.databaseValue = databaseValue;
    }


}
