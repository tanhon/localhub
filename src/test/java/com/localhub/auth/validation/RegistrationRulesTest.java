package com.localhub.auth.validation;

import com.localhub.auth.dto.RegisterRequest;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** 验证新注册密码边界，不重复运行旧账号的登录密码测试 */
class RegistrationRulesTest {
    @ParameterizedTest
    @MethodSource("acceptedPasswords")
    void validate_shouldAcceptAllowedCharactersAndLengthBoundaries(String password) {
        assertDoesNotThrow(() -> RegistrationRules.validatePasswords(password, password));
    }

    static Stream<String> acceptedPasswords() {
        return Stream.of("Abcdef12", "Aa1" + "z".repeat(69), "Ab123456", "Abc!@#$%^&*._-2026");
    }

    @ParameterizedTest
    @MethodSource("rejectedPasswords")
    void validate_shouldRejectMissingShortOversizedOrDisallowedPassword(String password) {
        var error = assertThrows(BusinessException.class,
                () -> RegistrationRules.validatePasswords(password, password));
        assertEquals(ErrorCode.BAD_REQUEST, error.getErrorCode());
    }

    static Stream<String> rejectedPasswords() {
        return Stream.of(null, "", " ", "a".repeat(7), "a".repeat(73),
                "abcdefgh", "ABCDEFGH", "12345678", "abcdef12", "ABCDEF12", "Abcdefgh", "Abcdef!@",
                " Example-Password2026!", "Example-Password2026! ", "Example Password2026!",
                "Example\tPassword2026!", "Example\nPassword2026!", "Example\rPassword2026!",
                "Example\u3000Password2026!", "Example\u00a0Password2026!", "Example\u0000Password2026!",
                "Example中文Password2026!", "Example😀Password2026!", "Example/Password2026!",
                "Example'Password2026!", "Example\\Password2026!");
    }

    @ParameterizedTest
    @MethodSource("rejectedConfirmations")
    void validate_shouldRejectMissingOrDifferentConfirmation(String confirmation) {
        var error = assertThrows(BusinessException.class,
                () -> RegistrationRules.validatePasswords("Example-Password2026!", confirmation));
        assertEquals(ErrorCode.BAD_REQUEST, error.getErrorCode());
    }

    static Stream<String> rejectedConfirmations() {
        return Stream.of(null, "", " ", "example-Password2026!", "Example-Password2026! ", "a".repeat(73));
    }

    @Test
    void request_shouldNormalizeOnlyEmailAndMaskBothPasswords() {
        var request = new RegisterRequest(" user+test@example.com ", " password ", " confirmation ");
        assertEquals("user+test@example.com", request.email());
        assertEquals(" password ", request.password());
        assertEquals(" confirmation ", request.confirmPassword());
        assertEquals("RegisterRequest[credentials=REDACTED]", request.toString());
    }
}
