package com.localhub.venue.controller;

import com.localhub.common.response.ApiResponse;
import com.localhub.venue.domain.VenueStatus;
import com.localhub.venue.dto.AdminVenueResponse;
import com.localhub.venue.dto.CreateVenueRequest;
import com.localhub.venue.dto.UpdateVenueRequest;
import com.localhub.venue.service.VenueService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 管理端场馆接口
 */
@RestController
@RequestMapping("/api/admin/venues")
@Validated
public class AdminVenueController {

    private final VenueService venueService;

    public AdminVenueController(VenueService venueService) {
        this.venueService = venueService;
    }

    /**
     * 创建场馆
     *
     * @param request 创建场馆请求
     * @return 统一创建结果
     */
    @PostMapping
    public ApiResponse<AdminVenueResponse> createVenue(
            @Valid @RequestBody CreateVenueRequest request) {
        return ApiResponse.success(venueService.createVenue(request));
    }

    /**
     * 查询管理端场馆列表，可选择按关键字、城市和状态过滤
     *
     * @param keyword 场馆名称或地址关键字，可为空
     * @param city 城市，可为空
     * @param status 场馆状态，可为空
     * @return 统一场馆列表响应
     */
    @GetMapping
    public ApiResponse<List<AdminVenueResponse>> listVenues(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String city,
            @RequestParam(required = false) VenueStatus status) {
        return ApiResponse.success(
                venueService.listVenuesForAdmin(keyword, city, status)
        );
    }

    /**
     * 查询一个场馆，供管理端编辑页面回显数据
     *
     * @param id 场馆ID
     * @return 统一场馆详情响应
     */
    @GetMapping("/{id}")
    public ApiResponse<AdminVenueResponse> getVenue(
            @Positive(message = "场馆ID必须大于0") @PathVariable Long id) {
        return ApiResponse.success(venueService.getVenueById(id));
    }

    /**
     * 完整修改一个场馆
     *
     * @param id 场馆ID
     * @param request 修改场馆请求
     * @return 统一修改结果
     */
    @PutMapping("/{id}")
    public ApiResponse<AdminVenueResponse> updateVenue(
            @Positive(message = "场馆ID必须大于0") @PathVariable Long id,
            @Valid @RequestBody UpdateVenueRequest request) {
        return ApiResponse.success(venueService.updateVenue(id, request));
    }

    /**
     * 停用场馆，但不物理删除数据库记录
     *
     * @param id 场馆ID
     * @return 不携带数据的成功响应
     */
    @DeleteMapping("/{id}")
    public ApiResponse<Void> disableVenue(
            @Positive(message = "场馆ID必须大于0") @PathVariable Long id) {
        venueService.disableVenue(id);
        return ApiResponse.success();
    }
}
