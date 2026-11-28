package com.localhub.waitlist.controller;

import com.localhub.common.response.ApiResponse;
import com.localhub.common.response.PageResponse;
import com.localhub.waitlist.dto.AdminWaitlistFailureQuery;
import com.localhub.waitlist.dto.AdminWaitlistFailureResponse;
import com.localhub.waitlist.service.WaitlistAllocationFailureService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 管理端候补死信查询，沿用现有 ADMIN 路径鉴权 */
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
}
