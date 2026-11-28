package com.localhub.venue.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 创建场馆时接收的请求数据
 */
public record CreateVenueRequest(
        @NotBlank(message = "场馆名称不能为空")
        @Size(max = 100, message = "场馆名称不能超过100个字符")
        String name,

        @NotBlank(message = "所在城市不能为空")
        @Size(max = 50, message = "所在城市不能超过50个字符")
        String city,

        @Size(max = 50, message = "所在区县不能超过50个字符")
        String district,

        @NotBlank(message = "详细地址不能为空")
        @Size(max = 255, message = "详细地址不能超过255个字符")
        String address,

        @Size(max = 2000, message = "场馆介绍不能超过2000个字符")
        String description,

        @NotBlank(message = "联系电话不能为空")
        @Size(max = 30, message = "联系电话不能超过30个字符")
        String contactPhone
) {
}
