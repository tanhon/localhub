package com.localhub.agentaction.controller;

import com.localhub.agentaction.domain.AgentActionStatus;
import com.localhub.agentaction.dto.AgentActionResponse;
import com.localhub.agentaction.dto.PrepareAgentActionRequest;
import com.localhub.agentaction.service.AgentActionService;
import com.localhub.common.response.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 当前用户的 Agent 操作准备、查询、确认与拒绝入口。 */
@RestController
@RequestMapping("/api/agent-actions")
public class AgentActionController {
    private final AgentActionService agentActionService;

    public AgentActionController(AgentActionService agentActionService) {
        this.agentActionService = agentActionService;
    }

    @PostMapping
    public ApiResponse<AgentActionResponse> prepare(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody PrepareAgentActionRequest request
    ) {
        return ApiResponse.success(agentActionService.prepare(Long.parseLong(jwt.getSubject()), request));
    }

    @GetMapping("/{actionId}")
    public ApiResponse<AgentActionResponse> get(@AuthenticationPrincipal Jwt jwt, @PathVariable String actionId) {
        return ApiResponse.success(agentActionService.get(Long.parseLong(jwt.getSubject()), actionId));
    }

    @PostMapping("/{actionId}/confirm")
    public ResponseEntity<ApiResponse<AgentActionResponse>> confirm(
            @AuthenticationPrincipal Jwt jwt, @PathVariable String actionId) {
        long userId = Long.parseLong(jwt.getSubject());
        String authVersion = jwt.getClaimAsString("auth_version");
        AgentActionResponse action = agentActionService.confirm(userId, actionId, authVersion);
        ApiResponse<AgentActionResponse> body = ApiResponse.success(action);
        if (action.status() == AgentActionStatus.EXECUTING || action.status() == AgentActionStatus.UNKNOWN) {
            return ResponseEntity.accepted().body(body);
        }
        return ResponseEntity.ok(body);
    }

    @PostMapping("/{actionId}/reject")
    public ApiResponse<AgentActionResponse> reject(@AuthenticationPrincipal Jwt jwt, @PathVariable String actionId) {
        return ApiResponse.success(agentActionService.reject(Long.parseLong(jwt.getSubject()), actionId));
    }
}
