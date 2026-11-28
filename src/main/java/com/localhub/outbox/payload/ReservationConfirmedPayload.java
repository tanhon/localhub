package com.localhub.outbox.payload;

/** 正式预约成功时固定的通知内容。 */
public record ReservationConfirmedPayload(Long userId, Long orderId, String activityTitle) { }
