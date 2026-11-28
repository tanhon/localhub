package com.localhub.waitlist.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/**
 * 申请候补请求，用户身份单独获取，不允许在请求体中指定
 *
 * @param sessionId 希望候补的场次ID，每条申请等待一个名额
 */
public record CreateWaitlistRequest(
        @NotNull(message = "场次ID不能为空")
        @Positive(message = "场次ID必须大于0")
        Long sessionId
) {}
