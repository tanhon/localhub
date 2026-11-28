package com.localhub.auth.validation;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证密码输入规则，区分字符数量与UTF-8字节数量
 */
class PasswordRulesTest {

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n", "\u3000"})
    void validate_shouldRejectMissingOrBlankPassword(String password) {
        BusinessException exception = assertThrows(
                BusinessException.class, () -> PasswordRules.validate(password));

        assertEquals(ErrorCode.BAD_REQUEST, exception.getErrorCode());
        assertEquals("密码不能为空", exception.getMessage());
    }

    @ParameterizedTest
    @MethodSource("validPasswords")
    void validate_shouldAcceptPasswordsWithinByteLimit(String password) {
        assertDoesNotThrow(() -> PasswordRules.validate(password));
    }

    static Stream<String> validPasswords() {
        return Stream.of("LocalHub!21", "a".repeat(72), "中".repeat(24),
                "😀".repeat(18), "  Keep-My-Spaces!21  ");
    }

    @ParameterizedTest
    @MethodSource("oversizedPasswords")
    void validate_shouldRejectPasswordsExceeding72Utf8Bytes(String password) {
        BusinessException exception = assertThrows(
                BusinessException.class, () -> PasswordRules.validate(password));

        assertEquals(ErrorCode.BAD_REQUEST, exception.getErrorCode());
        assertEquals("密码超出长度限制", exception.getMessage());
    }

    static Stream<String> oversizedPasswords() {
        return Stream.of("a".repeat(73), "中".repeat(25), "😀".repeat(19));
    }
}
