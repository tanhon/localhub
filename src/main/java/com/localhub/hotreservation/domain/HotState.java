package com.localhub.hotreservation.domain;

/** 数据库中的模式、消费代次与进度，是重启和恢复的依据。 */
public record HotState(
        long sessionId,
        String phase,
        long generation,
        long consumerFence,
        long processedOffset,
        String barrierId,
        long barrierAfter) {
    public boolean acceptsUserCommands() {
        return switch (phase) {
            case "READY", "DRAINING", "REMOVAL_DRAINING", "RECOVERY_DRAINING" -> true;
            default -> false;
        };
    }

    public boolean canConsume() {
        return switch (phase) {
            case "PENDING", "DISABLED", "RETIRING", "RETIRED" -> false;
            default -> true;
        };
    }

    public boolean canAttach() {
        return canConsume() && !phase.equals("DISABLING");
    }
}
