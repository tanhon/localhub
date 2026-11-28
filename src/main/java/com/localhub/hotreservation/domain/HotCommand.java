package com.localhub.hotreservation.domain;

/** 服务端生成的不可变申请；登记时间和代次不接受客户端赋值。 */
public record HotCommand(
        long sessionId,
        String requestId,
        long userId,
        Long authVersion,
        Kind type,
        Long targetId,
        long generation,
        long admittedAt,
        long publishBefore) {
    /** 用户命令和内部控制命令使用不同的入口 */
    public enum Kind {
        RESERVE,
        JOIN_WAITLIST,
        LEAVE_WAITLIST,
        CANCEL_RESERVATION,
        MAINTAIN,
        BARRIER
    }
}
