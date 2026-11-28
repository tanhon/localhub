package com.localhub.common.response;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("统一 API 响应")
class ApiResponseTest {

    @Test
    @DisplayName("成功响应可以携带数据")
    void success_shouldContainData() {
        ApiResponse<String> response = ApiResponse.success("分类创建成功");

        assertAll(
                () -> assertEquals(200, response.code()),
                () -> assertEquals("success", response.message()),
                () -> assertEquals("分类创建成功", response.data())
        );
    }

    @Test
    @DisplayName("无数据成功响应的data为空")
    void success_shouldContainNullData_whenNoDataProvided() {
        ApiResponse<Void> response = ApiResponse.success();

        assertAll(
                () -> assertEquals(200, response.code()),
                () -> assertEquals("success", response.message()),
                () -> assertNull(response.data())
        );
    }

    @Test
    @DisplayName("成功响应可以使用自定义提示")
    void success_shouldContainCustomMessage() {
        ApiResponse<Long> response = ApiResponse.success("created", 10L);

        assertAll(
                () -> assertEquals(200, response.code()),
                () -> assertEquals("created", response.message()),
                () -> assertEquals(10L, response.data())
        );
    }

    @Test
    @DisplayName("失败响应包含错误码和错误提示")
    void failure_shouldContainCodeAndMessage() {
        ApiResponse<Void> response = ApiResponse.failure(409, "分类名称已存在");

        assertAll(
                () -> assertEquals(409, response.code()),
                () -> assertEquals("分类名称已存在", response.message()),
                () -> assertNull(response.data())
        );
    }
}
