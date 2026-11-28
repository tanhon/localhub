package com.localhub.auth.validation;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;

import java.nio.charset.StandardCharsets;

/**
 * 密码的输入限制
 */
public final class PasswordRules {

    private static final int MAX_BCRYPT_BYTES = 72;

    private PasswordRules() {
    }

    /**
     * 检查密码非空以及UTF-8字节长度
     *
     * @param rawPassword 用户输入的原始密码，不进行trim
     * @throws BusinessException 密码不符合输入限制时抛出
     */
    public static void validate(String rawPassword) {
        if (rawPassword == null || rawPassword.isBlank()) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST, "密码不能为空"
            );
        }

        if (rawPassword.getBytes(StandardCharsets.UTF_8).length
                > MAX_BCRYPT_BYTES) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST, "密码超出长度限制"
            );
        }
    }


}