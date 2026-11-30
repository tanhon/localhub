package com.localhub.auth.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 刷新令牌哈希记录，用于通过提交的令牌定位家族并识别历史令牌复用。
 */
@Getter
@Setter
@NoArgsConstructor
@TableName("auth_refresh_token")
public class AuthRefreshToken {

    @TableId(value = "token_hash", type = IdType.INPUT)
    private byte[] tokenHash;

    private Long familyId;

    private LocalDateTime createdAt;

    public AuthRefreshToken(byte[] tokenHash, Long familyId) {
        this.tokenHash = tokenHash;
        this.familyId = familyId;
    }
}
