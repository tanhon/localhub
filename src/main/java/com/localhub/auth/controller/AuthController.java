package com.localhub.auth.controller;

import com.localhub.auth.dto.CurrentUserResponse;
import com.localhub.auth.dto.LoginRequest;
import com.localhub.auth.dto.LoginResponse;
import com.localhub.auth.dto.RegisterRequest;
import com.localhub.auth.service.AuthService;
import com.localhub.auth.service.TokenRevocationService;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

/**
 * 用户登录、注册与当前账户查询接口
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;
    private final TokenRevocationService tokenRevocationService;

    /**
     * 注入认证业务接口
     *
     * @param authService            认证业务服务
     * @param tokenRevocationService 令牌撤销服务
     */
    public AuthController(AuthService authService, TokenRevocationService tokenRevocationService) {
        this.authService = authService;
        this.tokenRevocationService = tokenRevocationService;
    }

    /**
     * 核验账号密码并返回令牌
     *
     * @param request 登录的邮箱和密码
     * @return 禁止缓存的登录响应
     */
    @PostMapping("/login")
    public ResponseEntity<ApiResponse<LoginResponse>> login(
            @Valid
            @RequestBody
            LoginRequest request
    ) {
        LoginResponse response = authService.login(request.email(), request.password());

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(ApiResponse.success(response));
    }

    /**
     * 注册普通账号，成功后不自动登录
     *
     * @param request 注册邮箱、密码及确认密码
     * @return 禁止缓存的安全账户资料
     */
    @PostMapping("/register")
    public ResponseEntity<ApiResponse<CurrentUserResponse>> register(
            @Valid
            @RequestBody
            RegisterRequest request
    ) {
        CurrentUserResponse response = authService.register(request);

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(ApiResponse.success(response));
    }

    @PostMapping("/logout")
    public ResponseEntity<ApiResponse<Void>> logout(
            @AuthenticationPrincipal Jwt jwt
    ) {
        try {
            tokenRevocationService.revoke(
                    jwt.getId(),
                    Long.valueOf(jwt.getSubject()),
                    jwt.getExpiresAt()
            );
        } catch (DataAccessException exception) {
            throw new BusinessException(
                    ErrorCode.SERVICE_UNAVAILABLE,
                    "服务暂不可用，请稍后重试",
                    exception
            );
        }


        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(ApiResponse.success());
    }


    /**
     * 返回当前已认证用户的账户资料，不接受客户端指定用户ID
     *
     * @param jwt Spring Security验证通过后的JWT身份
     * @return 禁止缓存的当前账户资料
     */
    @GetMapping("/me")
    public ResponseEntity<ApiResponse<CurrentUserResponse>> currentUser(
            @AuthenticationPrincipal Jwt jwt
    ) {
        Long userId = Long.valueOf(jwt.getSubject());
        CurrentUserResponse response = authService.getCurrentUser(userId);

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(ApiResponse.success(response));
    }


}
