package com.localhub.venue.service;

import com.localhub.venue.dto.CreateVenueRequest;
import com.localhub.venue.dto.AdminVenueResponse;
import com.localhub.venue.dto.UpdateVenueRequest;
import com.localhub.venue.dto.VenueResponse;
import com.localhub.venue.domain.VenueStatus;

import java.util.List;

/**
 * 场馆业务接口
 */
public interface VenueService {

    /**
     * 查询所有启用的场馆，并按照地区和名称稳定排序
     *
     * @return 启用的场馆列表
     */
    List<VenueResponse> listEnabledVenues();

    /**
     * 创建一个默认启用的场馆
     *
     * @param request 创建场馆请求
     * @return 创建后的场馆数据
     */
    AdminVenueResponse createVenue(CreateVenueRequest request);

    /**
     * 按管理端条件查询场馆，结果包含已停用数据及状态
     *
     * @param keyword 场馆名称或地址关键字，可为空
     * @param city 城市，可为空
     * @param status 场馆状态，可为空
     * @return 符合条件的场馆列表
     */
    List<AdminVenueResponse> listVenuesForAdmin(
            String keyword,
            String city,
            VenueStatus status);

    /**
     * 根据 ID 查询场馆
     *
     * @param id 场馆ID
     * @return 场馆数据
     */
    AdminVenueResponse getVenueById(Long id);

    /**
     * 修改场馆
     *
     * @param id 场馆ID
     * @param request 修改请求
     * @return 修改后的场馆数据
     */
    AdminVenueResponse updateVenue(Long id, UpdateVenueRequest request);

    /**
     * 停用场馆
     *
     * @param id 场馆ID
     */
    void disableVenue(Long id);
}
