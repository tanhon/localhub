package com.localhub.user.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 用户账号数据库实体，不直接作为登录接口的响应
 */
@Getter
@Setter
@NoArgsConstructor
@TableName("app_user")
public class AppUser {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String email;

    @JsonIgnore
    private String passwordHash;

    private String displayName;

    private String avatarUrl;

    private long authVersion;

    private SystemRole systemRole;

    private AppUserStatus status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
