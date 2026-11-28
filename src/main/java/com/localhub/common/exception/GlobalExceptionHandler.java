package com.localhub.common.exception;

import com.localhub.common.response.ApiResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 将项目异常转换为统一 API 响应
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 处理业务异常
     *
     * @param exception 业务异常
     * @return 统一业务错误响应
     */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusinessException(BusinessException exception) {
        ErrorCode errorCode = exception.getErrorCode();

        log.warn(
                "业务请求失败: code={}, message={}",
                errorCode.getCode(),
                exception.getMessage()
        );

        return buildResponse(
                errorCode,
                exception.getMessage()
        );
    }

    /**
     * 处理请求体参数校验异常
     *
     * @param exception 请求体参数校验异常
     * @return 统一参数错误响应
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodArgumentNotValid(
            MethodArgumentNotValidException exception) {

        FieldError fieldError = exception.getBindingResult()
                .getFieldErrors()
                .stream()
                .findFirst()
                .orElse(null);

        String message;

        if (fieldError == null) {
            message = ErrorCode.BAD_REQUEST.getDefaultMessage();
        } else if (fieldError.isBindingFailure()) {
            message = "请求参数格式不正确";
        } else {
            message = fieldError.getDefaultMessage();
        }

        log.warn(
                "请求体参数校验失败: {}",
                message
        );

        return buildResponse(
                ErrorCode.BAD_REQUEST,
                message
        );
    }

    /**
     * 处理查询参数和路径参数校验异常
     *
     * @param exception 参数约束校验异常
     * @return 统一参数错误响应
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(
            ConstraintViolationException exception) {

        String message = exception.getConstraintViolations()
                .stream()
                .map(ConstraintViolation::getMessage)
                .findFirst()
                .orElse(ErrorCode.BAD_REQUEST.getDefaultMessage());

        log.warn(
                "请求参数校验失败: {}",
                message
        );

        return buildResponse(
                ErrorCode.BAD_REQUEST,
                message
        );
    }

    /**
     * 处理Controller方法参数校验异常
     *
     * @param exception 方法参数校验异常
     * @return 统一参数错误响应
     */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ApiResponse<Void>> handleHandlerMethodValidation(
            HandlerMethodValidationException exception) {

        String message = exception.getParameterValidationResults()
                .stream()
                .flatMap(result -> result.getResolvableErrors().stream())
                .map(MessageSourceResolvable::getDefaultMessage)
                .filter(value -> value != null && !value.isBlank())
                .findFirst()
                .orElse(ErrorCode.BAD_REQUEST.getDefaultMessage());

        log.warn(
                "Controller方法参数校验失败: {}",
                message
        );

        return buildResponse(
                ErrorCode.BAD_REQUEST,
                message
        );
    }

    /**
     * 处理请求体无法读取异常
     *
     * @param exception 请求体读取异常
     * @return 统一参数错误响应
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleUnreadableMessage(
            HttpMessageNotReadableException exception) {

        log.warn(
                "请求体无法读取: {}",
                exception.getMessage()
        );

        return buildResponse(
                ErrorCode.BAD_REQUEST,
                "请求体格式不正确"
        );
    }

    /**
     * 处理查询参数或路径参数类型不匹配
     *
     * @param exception 参数转换异常
     * @return 统一参数错误响应
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleTypeMismatch(
            MethodArgumentTypeMismatchException exception) {

        log.warn(
                "请求参数类型不正确: parameter={}, value={}",
                exception.getName(),
                exception.getValue()
        );

        return buildResponse(
                ErrorCode.BAD_REQUEST,
                "请求参数格式不正确"
        );
    }

    /**
     * 处理数据库唯一约束异常
     *
     * @param exception 唯一约束异常
     * @return 统一数据冲突响应
     */
    @ExceptionHandler(DuplicateKeyException.class)
    public ResponseEntity<ApiResponse<Void>> handleDuplicateKey(DuplicateKeyException exception) {

        log.warn(
                "数据库唯一约束冲突: {}",
                exception.getMessage()
        );

        return buildResponse(
                ErrorCode.CONFLICT,
                "数据已存在，请勿重复提交"
        );
    }

    /**
     * 业务事务退出并回滚后，将死锁或锁等待超时转换为明确的冲突响应
     *
     * @param exception 数据库锁冲突，不包含普通唯一约束或其他SQL错误
     * @return 统一409响应，不暴露SQL，不在失败事务内自动重试
     */
    @ExceptionHandler(PessimisticLockingFailureException.class)
    public ResponseEntity<ApiResponse<Void>> handleLockConflict(
            PessimisticLockingFailureException exception
    ) {

        log.warn(
                "数据库锁冲突，事务已退出，异常类型={}",
                exception.getClass().getSimpleName()
        );

        return buildResponse(
                ErrorCode.CONFLICT,
                "当前操作与其他请求冲突，请稍后重试"
        );
    }

    /**
     * 将缺失资源转换为404，避免被通用异常处理误报为500
     *
     * @param exception 资源不存在异常
     * @return 统一资源不存在响应
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleResourceNotFound(
            NoResourceFoundException exception) {

        log.warn(
                "请求的资源不存在: path={}",
                exception.getResourcePath()
        );

        return buildResponse(
                ErrorCode.NOT_FOUND,
                "请求的资源不存在"
        );
    }

    /**
     * 处理未被其他方法匹配的服务器异常
     *
     * @param exception 未知异常
     * @return 统一服务器错误响应
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpectedException(Exception exception) {

        log.error(
                "未处理的服务器异常",
                exception
        );

        return buildResponse(
                ErrorCode.INTERNAL_SERVER_ERROR,
                ErrorCode.INTERNAL_SERVER_ERROR.getDefaultMessage()
        );
    }

    /**
     * 根据错误码和提示构造响应
     *
     * @param errorCode 统一错误码
     * @param message 错误提示
     * @return 带有对应 HTTP 状态码的统一响应
     */
    private ResponseEntity<ApiResponse<Void>> buildResponse(
            ErrorCode errorCode,
            String message
    ) {

        return ResponseEntity
                .status(errorCode.getCode())
                .body(ApiResponse.failure(
                        errorCode.getCode(),
                        message
                ));
    }
}
