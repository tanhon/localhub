package com.localhub.activity.controller;

import com.localhub.activity.service.PublicActivityHotspotService;
import com.localhub.common.response.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 查询和替换公开活动详情热点名单。 */
@RestController
@RequestMapping("/api/admin/activity-detail-hotspots")
public class AdminActivityHotspotController {
    private final PublicActivityHotspotService hotspots;

    public AdminActivityHotspotController(PublicActivityHotspotService hotspots) {
        this.hotspots = hotspots;
    }

    @GetMapping
    public ApiResponse<List<Long>> list() {
        return ApiResponse.success(hotspots.activityIds());
    }

    @PutMapping
    public ApiResponse<List<Long>> replace(@Valid @RequestBody ReplaceHotspots request) {
        return ApiResponse.success(hotspots.replaceActivityIds(request.activityIds()));
    }

    /** 完整活动名单，传空数组清空。 */
    public record ReplaceHotspots(@NotNull List<@NotNull @Positive Long> activityIds) {}
}
