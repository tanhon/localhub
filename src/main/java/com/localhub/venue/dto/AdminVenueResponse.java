package com.localhub.venue.dto;

import com.localhub.venue.domain.VenueStatus;

/**
 * 返回给管理端的场馆数据
 *
 * @param id 场馆ID
 * @param name 场馆名称
 * @param city 所在城市
 * @param district 所在区县
 * @param address 详细地址
 * @param description 场馆介绍
 * @param contactPhone 联系电话
 * @param status 场馆状态
 */
public record AdminVenueResponse(
        Long id,
        String name,
        String city,
        String district,
        String address,
        String description,
        String contactPhone,
        VenueStatus status
) {
}
