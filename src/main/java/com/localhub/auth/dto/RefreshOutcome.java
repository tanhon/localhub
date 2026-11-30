package com.localhub.auth.dto;

/**
 * 刷新令牌轮换结果，区分成功轮换、无效/过期与历史令牌复用撤销。
 */
public record RefreshOutcome(Status status, IssuedRefreshSession session) {

    public enum Status {
        ROTATED,
        INVALID,
        REUSED
    }

    public static RefreshOutcome rotated(IssuedRefreshSession session) {
        return new RefreshOutcome(Status.ROTATED, session);
    }

    public static RefreshOutcome invalid() {
        return new RefreshOutcome(Status.INVALID, null);
    }

    public static RefreshOutcome reused() {
        return new RefreshOutcome(Status.REUSED, null);
    }

    @Override
    public String toString() {
        return "RefreshOutcome[status=%s, session=%s]".formatted(status, session);
    }
}
