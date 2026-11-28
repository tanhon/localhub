package com.localhub.waitlist.domain;

/**
 * 能确定的候补消息失败原因
 */
public enum WaitlistAllocationFailureCode {
    INVALID_JSON,
    INVALID_EVENT_ID,
    INVALID_ARGUMENT,
    EVENT_NOT_FOUND,
    SESSION_MISMATCH,
    DATABASE_LOCK,
    PROCESSING_ERROR
}
