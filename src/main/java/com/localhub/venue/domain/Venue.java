package com.localhub.venue.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 场馆数据库实体
 */
@Getter
@Setter
@NoArgsConstructor
@TableName("venue")
public class Venue {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String name;

    private String city;

    private String district;

    private String address;

    private String description;

    private String contactPhone;

    private VenueStatus status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
