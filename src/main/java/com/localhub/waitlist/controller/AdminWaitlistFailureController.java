package com.localhub.waitlist.controller;

import com.localhub.common.response.ApiResponse;
import com.localhub.common.response.PageResponse;
import com.localhub.outbox.dto.RetryOutboxEventRequest;
import com.localhub.waitlist.dto.AdminWaitlistFailureQuery;
import com.localhub.waitlist.dto.AdminWaitlistFailureResponse;
import com.localhub.waitlist.service.WaitlistAllocationFailureService;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** 管理端候补死信查询与复核恢复，沿用现有 ADMIN 路径鉴权。 */
@RestController
@RequestMapping("/api/admin/waitlist-failures")
public class AdminWaitlistFailureController {

    private final WaitlistAllocationFailureService failures;

    public AdminWaitlistFailureController(WaitlistAllocationFailureService failures) {
        this.failures = failures;
    }

    /** 分页查询失败记录，可按 Outbox 事件 ID 过滤 */
    @GetMapping
    public ApiResponse<PageResponse<AdminWaitlistFailureResponse>> list(
            @Valid @ModelAttribute AdminWaitlistFailureQuery query
    ) {
        return ApiResponse.success(failures.listArchived(query));
    }

    /** 复核已有死信归档的候补分配事件。 */
    @PostMapping("/{eventId}/recover")
    public ApiResponse<Void> recover(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID eventId,
            @Valid @RequestBody RetryOutboxEventRequest request
    ) {
        failures.recoverDeadLetteredEvent(Long.valueOf(jwt.getSubject()), eventId, request);
        return ApiResponse.success("消费死信恢复已完成，请查询事件和候补状态", null);
    }
}
