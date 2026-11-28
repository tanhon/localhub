package com.localhub.common.response;

/**
 * Web 接口统一响应结构
 *
 * @param code    业务状态码
 * @param message 响应说明
 * @param data    响应数据
 * @param <T>     响应数据类型
 */
public record ApiResponse<T>(int code, String message, T data) {

    private static final int SUCCESS_CODE = 200;
    private static final String DEFAULT_SUCCESS_MESSAGE = "success";

    /**
     * 创建一个不携带响应数据的成功结果
     *
     * @return 成功响应
     */
    public static ApiResponse<Void> success() {
        return new ApiResponse<>(SUCCESS_CODE, DEFAULT_SUCCESS_MESSAGE, null);
    }

    /**
     * 创建一个携带响应数据的成功结果
     *
     * @param data 响应数据
     * @param <T> 响应数据类型
     * @return 成功响应
     */
    public static <T> ApiResponse<T> success(T data) {
        return success(DEFAULT_SUCCESS_MESSAGE, data);
    }

    /**
     * 创建一个携带自定义提示和响应数据的成功结果
     *
     * @param message 响应说明
     * @param data 响应数据
     * @param <T> 响应数据类型
     * @return 成功响应
     */
    public static <T> ApiResponse<T> success(String message, T data) {
        return new ApiResponse<>(SUCCESS_CODE, message, data);
    }

    /**
     * 创建失败结果
     *
     * <p>实际 HTTP 状态码由 Controller 或全局异常处理器设置</p>
     * <p>此处的 {@code code} 是响应体中的业务状态码</p>
     *
     * @param code 业务状态码
     * @param message 失败说明
     * @param <T> 响应数据类型
     * @return 失败响应
     */
    public static <T> ApiResponse<T> failure(int code, String message) {
        return new ApiResponse<>(code, message, null);
    }
}
