package com.localhub.hotreservation.domain;

/** 持久化的热点阶段，名称用于 MySQL 和管理接口。 */
public enum HotSessionPhase {
    PENDING,
    INITIALIZING,
    READY,
    DRAINING,
    PAUSED,
    RECOVERY_DRAINING,
    RECOVERED,
    REMOVAL_DRAINING,
    DISABLING,
    DISABLED,
    RETIRING,
    RETIRED;

    /** 允许处理当前代用户命令。排空中仍可处理既有申请。 */
    public boolean acceptsUserCommands() {
        return this == READY || isDraining();
    }

    /** 已接管的消费者能否推进日志。 */
    public boolean canConsume() {
        return switch (this) {
            case PENDING, DISABLED, RETIRING, RETIRED -> false;
            default -> true;
        };
    }

    /** 能否接入日志并领取消费资格。 */
    public boolean canAttach() {
        return canConsume() && this != DISABLING;
    }

    /** 正在等待 Stream 屏障完成的阶段。 */
    public boolean isDraining() {
        return this == DRAINING || this == RECOVERY_DRAINING || this == REMOVAL_DRAINING;
    }

    /** 正在退出热点模式或清理退役资源。 */
    public boolean isLeaving() {
        return this == REMOVAL_DRAINING || this == DISABLING || this == RETIRING;
    }

    /** 尚未启用或已经关闭热点模式。 */
    public boolean isInactive() {
        return this == PENDING || this == DISABLED || this == RETIRED;
    }
}
