package com.localhub.outbox.controller;

import com.localhub.common.response.ApiResponse;
import com.localhub.common.response.PageResponse;
import com.localhub.outbox.dto.AdminOutboxEventDetailResponse;
import com.localhub.outbox.dto.AdminOutboxEventQuery;
import com.localhub.outbox.dto.AdminOutboxEventResponse;
import com.localhub.outbox.dto.AdminOutboxPublicationQuery;
import com.localhub.outbox.dto.AdminOutboxPublicationResponse;
import com.localhub.outbox.dto.RetryOutboxEventRequest;
import com.localhub.outbox.service.OutboxEventRetryService;
import com.localhub.outbox.service.OutboxEventService;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * 管理端Outbox事件排查接口，访问权限由安全过滤链限制为ADMIN
 */
@RestController
@RequestMapping("/api/admin/outbox-events")
public class AdminOutboxEventController {

    private final OutboxEventService outboxEventService;
    private final OutboxEventRetryService outboxEventRetryService;


    public AdminOutboxEventController(
            OutboxEventService outboxEventService,
            OutboxEventRetryService outboxEventRetryService
    ) {
        this.outboxEventService = outboxEventService;
        this.outboxEventRetryService = outboxEventRetryService;
    }

    /**
     * 分页查询事件，不触发处理或修改状态
     *
     * @param query URL中的状态与分页条件
     * @return 统一事件分页响应
     */
    @GetMapping
    public ApiResponse<PageResponse<AdminOutboxEventResponse>> listEvents(
            @Valid @ModelAttribute AdminOutboxEventQuery query
    ) {
        return ApiResponse.success(
                outboxEventService.listEventsForAdmin(query)
        );
    }

    /** 分页查看候补分配事件的 MQ 发布进度，默认只看发布 DEAD */
    @GetMapping("/publications")
    public ApiResponse<PageResponse<AdminOutboxPublicationResponse>> listPublications(
            @Valid @ModelAttribute AdminOutboxPublicationQuery query
    ) {
        return ApiResponse.success(outboxEventService.listPublicationsForAdmin(query));
    }

    /** 按监控日志中的事件 ID 查看处理和发布状态。 */
    @GetMapping("/{eventId}")
    public ApiResponse<AdminOutboxEventDetailResponse> getEvent(@PathVariable UUID eventId) {
        return ApiResponse.success(outboxEventService.getEventForAdmin(eventId));
    }

    /**
     * 登记人工重试，同一次请求重复发送时不再次恢复事件
     *
     * @param jwt 已通过认证的管理员JWT
     * @param eventId 路径中的事件ID
     * @param request 本次操作的请求ID和理由
     * @return 登记确认，不代表通知已经生成
     */
    @PostMapping("/{eventId}/retry")
    public ApiResponse<Void> retryEvent(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID eventId,
            @Valid @RequestBody RetryOutboxEventRequest request
    ) {
        // 操作人身份来自已验证JWT，不接受前端指定管理员ID
        Long operatorId = Long.valueOf(jwt.getSubject());

        outboxEventRetryService.retryDeadEvent(
                operatorId,
                eventId,
                request
        );

        return ApiResponse.success(
                "重试请求已登记，请查询事件处理结果",
                null
        );
    }

    /** 登记人工重发，不在 HTTP 请求内调用 RabbitMQ */
    @PostMapping("/publications/{eventId}/retry")
    public ApiResponse<Void> retryPublication(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID eventId,
            @Valid @RequestBody RetryOutboxEventRequest request
    ) {
        outboxEventRetryService.retryDeadPublication(
                Long.valueOf(jwt.getSubject()),
                eventId,
                request
        );
        return ApiResponse.success("重发请求已登记，请查询发布结果", null);
    }

}
