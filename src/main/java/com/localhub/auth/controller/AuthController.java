package com.localhub.auth.controller;

import com.localhub.auth.config.RefreshTokenCookieSupport;
import com.localhub.auth.dto.CurrentUserResponse;
import com.localhub.auth.dto.IssuedRefreshSession;
import com.localhub.auth.dto.LoginRequest;
import com.localhub.auth.dto.LoginResponse;
import com.localhub.auth.dto.RefreshOutcome;
import com.localhub.auth.dto.RegisterRequest;
import com.localhub.auth.service.AuthService;
import com.localhub.auth.service.RefreshTokenService;
import com.localhub.auth.service.TokenRevocationService;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

/**
 * 用户登录、注册、刷新令牌与当前账户查询接口
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final String UNTRUSTED_ORIGIN_MESSAGE = "请求来源不受信任";
    private static final String INVALID_REFRESH_MESSAGE = "登录已失效，请重新登录";
    private static final String SERVICE_UNAVAILABLE_MESSAGE = "服务暂不可用，请稍后重试";

    private final AuthService authService;
    private final TokenRevocationService tokenRevocationService;
    private final RefreshTokenService refreshTokenService;
    private final RefreshTokenCookieSupport refreshTokenCookieSupport;

    /**
     * 注入认证、令牌撤销与刷新令牌业务组件
     *
     * @param authService               认证业务服务
     * @param tokenRevocationService    访问令牌撤销服务
     * @param refreshTokenService       刷新令牌服务
     * @param refreshTokenCookieSupport 刷新令牌 Cookie 与来源校验辅助组件
     */
    public AuthController(
            AuthService authService,
            TokenRevocationService tokenRevocationService,
            RefreshTokenService refreshTokenService,
            RefreshTokenCookieSupport refreshTokenCookieSupport
    ) {
        this.authService = authService;
        this.tokenRevocationService = tokenRevocationService;
        this.refreshTokenService = refreshTokenService;
        this.refreshTokenCookieSupport = refreshTokenCookieSupport;
    }

    /**
     * 核验账号密码并返回令牌；请求携带白名单浏览器 Origin 时同时签发 HttpOnly 刷新令牌 Cookie
     *
     * @param request     登录的邮箱和密码
     * @param httpRequest 当前 HTTP 请求
     * @return 禁止缓存的登录响应
     */
    @PostMapping("/login")
    public ResponseEntity<ApiResponse<?>> login(
            @Valid
            @RequestBody
            LoginRequest request,
            HttpServletRequest httpRequest
    ) {
        RefreshTokenCookieSupport.LoginOriginDecision originDecision =
                refreshTokenCookieSupport.classifyLoginOrigin(httpRequest.getHeader(HttpHeaders.ORIGIN));

        if (originDecision == RefreshTokenCookieSupport.LoginOriginDecision.FORBIDDEN) {
            return noStoreFailure(ErrorCode.FORBIDDEN, UNTRUSTED_ORIGIN_MESSAGE);
        }

        if (originDecision == RefreshTokenCookieSupport.LoginOriginDecision.ALLOWED) {
            IssuedRefreshSession session;
            try {
                session = refreshTokenService.loginWithRefresh(request.email(), request.password());
            } catch (DataAccessException exception) {
                return noStoreFailure(ErrorCode.SERVICE_UNAVAILABLE, SERVICE_UNAVAILABLE_MESSAGE);
            }
            ResponseCookie cookie = refreshTokenCookieSupport.buildCookie(
                    session.refreshToken(),
                    session.remainingTtl()
            );
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.PRAGMA, "no-cache")
                    .header(HttpHeaders.SET_COOKIE, cookie.toString())
                    .body(ApiResponse.success(session.loginResponse()));
        }

        LoginResponse response = authService.login(request.email(), request.password());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(ApiResponse.success(response));
    }

    /**
     * 使用 HttpOnly 刷新令牌 Cookie 换取新的访问令牌并严格轮换刷新令牌
     *
     * @param httpRequest 当前 HTTP 请求
     * @return 禁止缓存的刷新响应
     */
    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<?>> refresh(HttpServletRequest httpRequest) {
        if (!refreshTokenCookieSupport.isAllowedOrigin(httpRequest.getHeader(HttpHeaders.ORIGIN))) {
            return noStoreFailure(ErrorCode.FORBIDDEN, UNTRUSTED_ORIGIN_MESSAGE);
        }

        String rawRefreshToken = refreshTokenCookieSupport.extractRefreshToken(httpRequest);
        RefreshOutcome outcome;
        try {
            outcome = refreshTokenService.refresh(rawRefreshToken);
        } catch (DataAccessException exception) {
            return noStoreFailure(ErrorCode.SERVICE_UNAVAILABLE, SERVICE_UNAVAILABLE_MESSAGE);
        }

        if (outcome.status() == RefreshOutcome.Status.ROTATED) {
            IssuedRefreshSession session = outcome.session();
            ResponseCookie cookie = refreshTokenCookieSupport.buildCookie(
                    session.refreshToken(),
                    session.remainingTtl()
            );
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.PRAGMA, "no-cache")
                    .header(HttpHeaders.SET_COOKIE, cookie.toString())
                    .body(ApiResponse.success(session.loginResponse()));
        }

        return ResponseEntity.status(ErrorCode.UNAUTHORIZED.getCode())
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header(HttpHeaders.SET_COOKIE, refreshTokenCookieSupport.clearCookie().toString())
                .body(ApiResponse.failure(ErrorCode.UNAUTHORIZED.getCode(), INVALID_REFRESH_MESSAGE));
    }

    /**
     * 通过 HttpOnly 刷新令牌 Cookie 幂等撤销刷新家族并清除 Cookie
     *
     * @param httpRequest 当前 HTTP 请求
     * @return 禁止缓存的登出响应
     */
    @PostMapping("/refresh/logout")
    public ResponseEntity<ApiResponse<Void>> logoutRefresh(HttpServletRequest httpRequest) {
        if (!refreshTokenCookieSupport.isAllowedOrigin(httpRequest.getHeader(HttpHeaders.ORIGIN))) {
            return noStoreVoidFailure(ErrorCode.FORBIDDEN, UNTRUSTED_ORIGIN_MESSAGE);
        }

        String rawRefreshToken = refreshTokenCookieSupport.extractRefreshToken(httpRequest);
        try {
            refreshTokenService.revokeByToken(rawRefreshToken);
        } catch (DataAccessException exception) {
            return noStoreVoidFailure(ErrorCode.SERVICE_UNAVAILABLE, SERVICE_UNAVAILABLE_MESSAGE);
        }

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header(HttpHeaders.SET_COOKIE, refreshTokenCookieSupport.clearCookie().toString())
                .body(ApiResponse.success());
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
                    SERVICE_UNAVAILABLE_MESSAGE,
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

    private ResponseEntity<ApiResponse<?>> noStoreFailure(ErrorCode errorCode, String message) {
        return ResponseEntity.status(errorCode.getCode())
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(ApiResponse.failure(errorCode.getCode(), message));
    }

    private ResponseEntity<ApiResponse<Void>> noStoreVoidFailure(ErrorCode errorCode, String message) {
        return ResponseEntity.status(errorCode.getCode())
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(ApiResponse.failure(errorCode.getCode(), message));
    }

}
