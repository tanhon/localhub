package com.localhub.venue.controller;

import com.localhub.common.response.ApiResponse;
import com.localhub.venue.dto.VenueResponse;
import com.localhub.venue.service.VenueService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 公开场馆接口
 */
@RestController
@RequestMapping("/api/venues")
public class VenueController {

    private final VenueService venueService;

    public VenueController(VenueService venueService) {
        this.venueService = venueService;
    }

    /**
     * 查询启用的场馆
     *
     * @return 统一场馆列表响应
     */
    @GetMapping
    public ApiResponse<List<VenueResponse>> listEnabledVenues() {
        return ApiResponse.success(venueService.listEnabledVenues());
    }
}
