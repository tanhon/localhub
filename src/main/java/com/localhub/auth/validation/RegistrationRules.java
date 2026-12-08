package com.localhub.auth.validation;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;

/**
 * 新注册账号专用的密码规则
 */
public final class RegistrationRules {

    private static final int MIN_PASSWORD_CHARACTERS = 8;

    private RegistrationRules() {
    }

    /**
     * 检查注册密码及确认密码
     *
     * @param password        原始密码
     * @param confirmPassword 二次确认密码
     * @throws BusinessException 密码不符合规则或两次输入不一致
     */
    public static void validatePasswords(
            String password,
            String confirmPassword
    ) {
        PasswordRules.validate(password);
        PasswordRules.validate(confirmPassword);

        if (!password.matches("[A-Za-z0-9!@#$%^&*._-]+")) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "密码不能含有非法字符"
            );
        }

        if (!password.equals(confirmPassword)) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "两次输入的密码不一致"
            );
        }

        // 按Unicode码点计数，避免把某些字符按两个char计算
        int characterCount = password.codePointCount(
                0, password.length()
        );

        if (characterCount < MIN_PASSWORD_CHARACTERS) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "密码长度不能少于" + MIN_PASSWORD_CHARACTERS + "个字符"
            );
        }

        if (!hasRequiredCharacterTypes(password)) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "密码需包含大小写字母和数字"
            );
        }

    }

    private static boolean hasRequiredCharacterTypes(String password) {
        boolean hasUpper = false;
        boolean hasLower = false;
        boolean hasDigit = false;
        for (int i = 0; i < password.length(); i++) {
            char ch = password.charAt(i);
            if (ch >= 'A' && ch <= 'Z') {
                hasUpper = true;
            } else if (ch >= 'a' && ch <= 'z') {
                hasLower = true;
            } else if (ch >= '0' && ch <= '9') {
                hasDigit = true;
            }
            if (hasUpper && hasLower && hasDigit) {
                return true;
            }
        }
        return false;
    }


}
