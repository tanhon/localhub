package com.localhub.venue.dto;

/**
 * 返回给前端的场馆数据
 */
public record VenueResponse(
        Long id,
        String name,
        String city,
        String district,
        String address,
        String description,
        String contactPhone
) {
}
