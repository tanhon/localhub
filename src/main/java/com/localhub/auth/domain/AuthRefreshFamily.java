package com.localhub.auth.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 刷新令牌家族实体，对应一次浏览器登录会话的持久续签链。
 */
@Getter
@Setter
@NoArgsConstructor
@TableName("auth_refresh_family")
public class AuthRefreshFamily {

    @TableId(value = "family_id", type = IdType.AUTO)
    private Long familyId;

    private Long userId;

    private long authVersion;

    private LocalDateTime expiresAt;

    private LocalDateTime revokedAt;

    private byte[] currentTokenHash;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
