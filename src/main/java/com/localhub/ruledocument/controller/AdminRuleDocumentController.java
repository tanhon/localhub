package com.localhub.ruledocument.controller;

import com.localhub.common.response.ApiResponse;
import com.localhub.common.response.PageResponse;
import com.localhub.ruledocument.domain.RuleState.*;
import com.localhub.ruledocument.dto.RuleAdmin.*;
import com.localhub.ruledocument.service.RuleDocumentServiceImpl;
import com.localhub.ruledocument.service.RuleSyncServiceImpl;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/rule-documents")
@RequiredArgsConstructor
public class AdminRuleDocumentController {
    private final RuleDocumentServiceImpl documents;
    private final RuleSyncServiceImpl sync;

    private Admin admin(Jwt jwt) {
        return new Admin(Long.parseLong(jwt.getSubject()), jwt.getClaimAsString("auth_version"));
    }

    @PostMapping
    public ApiResponse<Version> create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Create request) {
        return ApiResponse.success(documents.create(admin(jwt), request));
    }

    @GetMapping
    public ApiResponse<PageResponse<Head>> list(@RequestParam(defaultValue = "1") @Min(1) int pageNum,
                                               @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize) {
        return ApiResponse.success(documents.list(pageNum, pageSize));
    }

    @PostMapping("/{docId}/versions")
    public ApiResponse<Version> draft(@AuthenticationPrincipal Jwt jwt, @PathVariable String docId,
                                      @Valid @RequestBody Draft request) {
        return ApiResponse.success(documents.draft(admin(jwt), docId, request));
    }

    @GetMapping("/{docId}/versions")
    public ApiResponse<PageResponse<Version>> versions(@PathVariable String docId,
            @RequestParam(defaultValue = "1") @Min(1) int pageNum,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int pageSize) {
        return ApiResponse.success(documents.versions(docId, pageNum, pageSize));
    }

    @GetMapping("/{docId}/versions/{no}")
    public ApiResponse<Detail> detail(@PathVariable String docId, @PathVariable @Min(1) int no) {
        return ApiResponse.success(documents.detail(docId, no));
    }

    @PostMapping("/{docId}/publish")
    public ResponseEntity<ApiResponse<TaskView>> publish(@AuthenticationPrincipal Jwt jwt, @PathVariable String docId,
                                                         @Valid @RequestBody SelectVersion request) {
        return accepted(sync.submit(admin(jwt), Operation.PUBLISH, docId, request.versionNo(), request.requestId()));
    }

    @PostMapping("/{docId}/rollback")
    public ResponseEntity<ApiResponse<TaskView>> rollback(@AuthenticationPrincipal Jwt jwt, @PathVariable String docId,
                                                          @Valid @RequestBody SelectVersion request) {
        return accepted(sync.submit(admin(jwt), Operation.ROLLBACK, docId, request.versionNo(), request.requestId()));
    }

    @PostMapping("/{docId}/archive")
    public ResponseEntity<ApiResponse<TaskView>> archive(@AuthenticationPrincipal Jwt jwt, @PathVariable String docId,
                                                         @Valid @RequestBody Command request) {
        return accepted(sync.submit(admin(jwt), Operation.ARCHIVE, docId, null, request.requestId()));
    }

    @PostMapping("/reconcile")
    public ResponseEntity<ApiResponse<TaskView>> reconcile(@AuthenticationPrincipal Jwt jwt,
                                                           @Valid @RequestBody Command request) {
        return accepted(sync.submit(admin(jwt), Operation.RECONCILE, null, null, request.requestId()));
    }

    @GetMapping("/sync-tasks/{taskId}")
    public ApiResponse<TaskView> task(@PathVariable String taskId) {
        return ApiResponse.success(sync.get(taskId));
    }

    @PostMapping("/sync-tasks/{taskId}/retry")
    public ApiResponse<TaskView> retry(@AuthenticationPrincipal Jwt jwt, @PathVariable String taskId,
                                       @Valid @RequestBody Command request) {
        return ApiResponse.success(sync.control(admin(jwt), taskId, request.requestId(), false));
    }

    @PostMapping("/sync-tasks/{taskId}/cancel")
    public ApiResponse<TaskView> cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable String taskId,
                                        @Valid @RequestBody Command request) {
        return ApiResponse.success(sync.control(admin(jwt), taskId, request.requestId(), true));
    }

    private ResponseEntity<ApiResponse<TaskView>> accepted(TaskView task) {
        return ResponseEntity.accepted().body(ApiResponse.success(task));
    }
}
