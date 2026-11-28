package com.localhub.hotreservation.dto;

import com.localhub.hotreservation.domain.HotCommand.Kind;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/**
 *  同一申请号只能绑定一种命令及一份参数。
 */
public record HotCommandRequest(
        @NotNull
        @Pattern(regexp = HotCommandRequest.REQUEST_ID_PATTERN)
        String requestId,

        @NotNull Kind type,
        @Positive Long targetId) {
    public static final String REQUEST_ID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final java.util.regex.Pattern REQUEST_ID = java.util.regex.Pattern.compile(REQUEST_ID_PATTERN);

    public static boolean validRequestId(String value) {
        return value != null && REQUEST_ID.matcher(value).matches();
    }
}
