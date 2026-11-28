package com.localhub.auth.service;

import com.localhub.auth.dto.LoginResponse;
import com.localhub.auth.dto.CurrentUserResponse;
import com.localhub.auth.dto.RegisterRequest;
import com.localhub.user.domain.AppUser;

/**
 * 用户身份认证业务接口
 */
public interface AuthService {


    /**
     * 核验用户提交的邮箱与密码
     *
     * @param email       登录邮箱
     * @param rawPassword 用户输入的原始密码
     * @return 通过核验的用户，仅供服务端内使用
     */
    AppUser verifyCredentials(String email, String rawPassword);


    /**
     * 核验邮箱和密码并签发访问令牌
     *
     * @param email 登录邮箱
     * @param rawPassword 用户输入的原始密码
     * @return 访问令牌和最少用户信息
     */
    LoginResponse login(String email, String rawPassword);


    /**
     * 注册普通用户，成功后不自动登录
     *
     * @param request 注册邮箱、密码及确认密码
     * @return 不包含密码或令牌的账户资料
     */
    CurrentUserResponse register(RegisterRequest request);


    /**
     * 查询已认证用户的当前账户资料，不签发或刷新令牌
     *
     * @param userId 从已验证的JWT取得的用户ID
     * @return 不包含密码或令牌的账户资料
     */
    CurrentUserResponse getCurrentUser(Long userId);

}
