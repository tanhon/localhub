package com.localhub.common.exception;

import com.localhub.common.response.ApiResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 验证缺失资源返回404，同时保留业务错误、参数错误和服务器异常各自的响应
 *
 * <p>未知地址经过真实MVC资源处理器，不通过手工构造异常替代路由验证
 */
@WebMvcTest(GlobalExceptionHandlerTest.StubController.class)
@Import(GlobalExceptionHandlerTest.StubController.class)
class GlobalExceptionHandlerTest {
    @Autowired
    private MockMvc mockMvc;

    @ParameterizedTest
    @ValueSource(strings = {
            "/__test__/missing-resource",
            "/assets/does-not-exist.css",
            "/api/route-that-does-not-exist",
            "/favicon-missing.svg"
    })
    void missingResource_shouldReturnUnifiedNotFoundInsteadOfServerError(String path) throws Exception {
        mockMvc.perform(get(path))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("请求的资源不存在"))
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andExpect(result -> assertInstanceOf(
                        NoResourceFoundException.class,
                        result.getResolvedException()
                ));
    }

    @Test
    void unexpectedFailure_shouldRemainServerErrorAndHideInternalDetails() throws Exception {
        var result = mockMvc.perform(get("/__test__/unexpected"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("服务器内部错误"))
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andReturn();

        assertFalse(result.getResponse().getContentAsString().contains("TEST_INTERNAL_DETAIL"));
    }

    @Test
    void businessNotFound_shouldKeepSpecificBusinessMessage() throws Exception {
        mockMvc.perform(get("/__test__/business-not-found"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("预约订单不存在"))
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void invalidParameter_shouldRemainBadRequest() throws Exception {
        mockMvc.perform(get("/__test__/number").param(
                "id",
                "abc"
        ))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("请求参数格式不正确"));
    }

    @Test
    void validRequest_shouldRemainSuccessful() throws Exception {
        mockMvc.perform(get("/__test__/number").param(
                "id",
                "7"
        ))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(7));
    }

    @Test
    void lockConflict_shouldReturn409AndHideDatabaseDetails() throws Exception {
        var result = mockMvc.perform(get("/__test__/lock-conflict"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("当前操作与其他请求冲突，请稍后重试"))
                .andExpect(jsonPath("$.data").isEmpty())
                .andReturn();
        assertFalse(result.getResponse().getContentAsString().contains("TEST_SQL_DETAIL"));
    }

    /** 只在本测试中注册的故障和成功入口，不增加生产接口 */
    @RestController
    static class StubController {
        /** 只验证MVC映射，真实锁异常另由数据库回归产生 */
        @GetMapping("/__test__/lock-conflict")
        public ApiResponse<Void> lockConflict() {
            throw new CannotAcquireLockException("TEST_SQL_DETAIL");
        }

        /** 产生真实服务器异常，确认404处理不会吞掉500 */
        @GetMapping("/__test__/unexpected")
        public ApiResponse<Void> unexpected() {
            throw new IllegalStateException("TEST_INTERNAL_DETAIL");
        }

        /** 保留业务404原有的具体提示 */
        @GetMapping("/__test__/business-not-found")
        public ApiResponse<Void> businessNotFound() {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "预约订单不存在"
            );
        }

        /** 使用同一入口验证参数转换失败与正常返回 */
        @GetMapping("/__test__/number")
        public ApiResponse<Long> number(@RequestParam("id") Long id) {
            return ApiResponse.success(id);
        }
    }
}
