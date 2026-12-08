package com.localhub.hotreservation.controller;

import com.localhub.common.response.ApiResponse;
import com.localhub.hotreservation.domain.HotState;
import com.localhub.hotreservation.dto.AdminHotSessionSummary;
import com.localhub.hotreservation.dto.HotCommandRequest;
import com.localhub.hotreservation.dto.HotPublishBacklog;
import com.localhub.hotreservation.service.HotSessionDiagnosticsService;
import com.localhub.hotreservation.service.HotSessionLifecycleService;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 管理热点名单、暂停恢复和场次诊断。 */
@RestController
@Validated
public class AdminHotSessionController {
    private final HotSessionLifecycleService lifecycle;
    private final HotSessionDiagnosticsService diagnostics;

    public AdminHotSessionController(HotSessionLifecycleService lifecycle,
                                     HotSessionDiagnosticsService diagnostics) {
        this.lifecycle = lifecycle;
        this.diagnostics = diagnostics;
    }

    /** 列出当前热点名单，供管理端查看已登记及待预热场次。 */
    @GetMapping("/api/admin/hot-sessions")
    public ApiResponse<List<Long>> listHotspots() {
        return ApiResponse.success(lifecycle.hotspotSessionIds());
    }

    /** 列出活跃及过渡中的热点场次摘要，包含活动标题、场次时间与当前状态。 */
    @GetMapping("/api/admin/hot-sessions/summaries")
    public ApiResponse<List<AdminHotSessionSummary>> listHotspotSummaries() {
        return ApiResponse.success(diagnostics.listHotSessionSummaries());
    }

    /** 登记热点场次并返回当前阶段，由定时预热继续准备资源。 */
    @PutMapping("/api/admin/hot-sessions/{sessionId}")
    public ApiResponse<HotState> addHotspot(@PathVariable @Positive long sessionId) {
        return ApiResponse.success(lifecycle.addHotspot(sessionId));
    }

    /** 请求移除场次并返回阶段，调用方可继续查询排空进度。 */
    @DeleteMapping("/api/admin/hot-sessions/{sessionId}")
    public ApiResponse<HotState> removeHotspot(@PathVariable @Positive long sessionId) {
        return ApiResponse.success(lifecycle.removeHotspot(sessionId));
    }

    /** 请求关闭新登记，返回操作后读取的阶段。消费到有效屏障后才完成暂停。 */
    @PostMapping("/api/admin/hot-sessions/{sessionId}/pause")
    public ApiResponse<HotState> pause(@PathVariable @Positive long sessionId) {
        lifecycle.pause(sessionId);
        return ApiResponse.success(diagnostics.findState(sessionId));
    }

    /** 待排空条件满足后恢复场次，并返回操作后的持久状态。 */
    @PostMapping("/api/admin/hot-sessions/{sessionId}/resume")
    public ApiResponse<HotState> resume(@PathVariable @Positive long sessionId) {
        lifecycle.resume(sessionId);
        return ApiResponse.success(diagnostics.findState(sessionId));
    }

    /** 查询持久状态。控制行缺失时按管理端接口返回 404。 */
    @GetMapping("/api/admin/hot-sessions/{sessionId}")
    public ApiResponse<HotState> state(@PathVariable @Positive long sessionId) {
        return ApiResponse.success(diagnostics.getRequiredState(sessionId));
    }

    /** 查询场次积压。提供原申请号时追加该申请的可观测进度。 */
    @GetMapping("/api/admin/hot-sessions/{sessionId}/publish-backlog")
    public ApiResponse<HotPublishBacklog> publishBacklog(
            @PathVariable @Positive long sessionId,
            @RequestParam(required = false)
            @Pattern(regexp = HotCommandRequest.REQUEST_ID_PATTERN)
            String requestId) {
        return ApiResponse.success(diagnostics.publishBacklog(sessionId, requestId));
    }
}
