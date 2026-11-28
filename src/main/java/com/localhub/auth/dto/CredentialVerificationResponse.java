package com.localhub.auth.dto;

/**
 * 账号密码核验成功后的响应
 *
 * @param userId      用户ID
 * @param displayName 用户显示名称
 */
public record CredentialVerificationResponse(
        Long userId,
        String displayName
) {


}
