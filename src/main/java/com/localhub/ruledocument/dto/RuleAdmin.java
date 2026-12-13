package com.localhub.ruledocument.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.localhub.ruledocument.domain.RuleState.*;
import com.localhub.ruledocument.dto.RuleProtocol.Summary;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

import java.time.LocalDateTime;

public final class RuleAdmin {
    private RuleAdmin() {}

    private static final String KEY = "[A-Za-z0-9_-]{1,64}";
    public record Admin(long userId, String authVersion) {}
    public record Create(@NotNull @Pattern(regexp = KEY) String requestId, @NotBlank String docId,
                         @NotBlank @JsonAlias("markdown") String markdownContent) {}
    public record Draft(@NotNull @Pattern(regexp = KEY) String requestId,
                        @NotBlank @JsonAlias("markdown") String markdownContent) {}
    public record SelectVersion(@NotNull @Pattern(regexp = KEY) String requestId,
                                @Positive @NotNull @JsonAlias("targetVersionNo") Integer versionNo) {}
    public record Command(@NotNull @Pattern(regexp = KEY) String requestId) {}

    public record Detail(Version version, String markdownContent) {}
    public record TaskView(String taskId, long syncRevision, long baseRevision, Operation operationType,
                           Long documentId, Long targetVersionId, TaskStatus status, int attemptCount,
                           int maxAttempts, LocalDateTime nextRetryAt, LocalDateTime leaseUntil,
                           LocalDateTime finishedAt, String errorCode, Summary summary) {}
}
