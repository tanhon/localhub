package com.localhub.auth.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.localhub.auth.dto.CurrentUserResponse;
import com.localhub.auth.dto.LoginResponse;
import com.localhub.auth.dto.RegisterRequest;
import com.localhub.auth.jwt.JwtTokenIssuer;
import com.localhub.auth.service.AuthService;
import com.localhub.auth.validation.PasswordRules;
import com.localhub.auth.validation.RegistrationRules;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.text.TextNormalizer;
import com.localhub.user.domain.AppUser;
import com.localhub.user.domain.AppUserStatus;
import com.localhub.user.domain.SystemRole;
import com.localhub.user.mapper.AppUserMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

import java.sql.SQLException;
import java.util.UUID;

/**
 * 负责凭据核验、JWT登录和当前账户资料查询
 */
@Service
public class AuthServiceImpl implements AuthService {

    // 插入新用户数据最多尝试三次
    private static final int MAX_NICKNAME_ATTEMPTS = 3;

    private static final int MYSQL_DUPLICATE_KEY_CODE = 1062;

    private static final String DEFAULT_NICKNAME_PREFIX = "user_";

    private static final String USER_EMAIL_UNIQUE_KEY =
            "uk_app_user_email";

    private static final String USER_NICKNAME_UNIQUE_KEY =
            "uk_app_user_display_name";

    private final AppUserMapper appUserMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenIssuer jwtTokenIssuer;

    /**
     * 注入用户查询和密码核验组件
     *
     * @param appUserMapper   用户数据访问接口
     * @param passwordEncoder 密码哈希与核验组件
     * @param jwtTokenIssuer  JWT签发组件
     */
    public AuthServiceImpl(AppUserMapper appUserMapper, PasswordEncoder passwordEncoder, JwtTokenIssuer jwtTokenIssuer) {
        this.appUserMapper = appUserMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenIssuer = jwtTokenIssuer;
    }


    /**
     * {@inheritDoc}
     */
    @Override
    public AppUser verifyCredentials(String email, String rawPassword) {
        PasswordRules.validate(rawPassword);

        String normalizedEmail = TextNormalizer.trimToNull(email);

        if (normalizedEmail == null || normalizedEmail.length() > 255) {
            throw new BusinessException(
                    ErrorCode.BAD_REQUEST,
                    "邮箱不能为空或长度过长"
            );
        }

        // 根据邮箱查询用户
        AppUser user = appUserMapper.selectOne(
                new LambdaQueryWrapper<AppUser>()
                        .eq(AppUser::getEmail, normalizedEmail)
        );

        if (user == null
                || !passwordEncoder.matches(
                rawPassword,
                user.getPasswordHash()
        )) {
            throw new BusinessException(
                    ErrorCode.UNAUTHORIZED,
                    "邮箱或密码错误"
            );
        }

        // 避免未核验密码就返回账号状态信息
        if (user.getStatus() != AppUserStatus.ENABLED) {
            throw new BusinessException(
                    ErrorCode.FORBIDDEN,
                    "当前账号不可用"
            );
        }

        return user;
    }


    /**
     * {@inheritDoc}
     */
    @Override
    public LoginResponse login(String email, String rawPassword) {
        // 核验账号密码
        AppUser appUser = verifyCredentials(email, rawPassword);

        // 用户ID需来自核验通过的数据库记录
        Jwt jwt = jwtTokenIssuer.issueAccessToken(
                appUser.getId(),
                appUser.getSystemRole(),
                appUser.getAuthVersion()
        );

        return new LoginResponse(
                jwt.getTokenValue(),
                "Bearer",
                jwt.getExpiresAt(),
                appUser.getId(),
                appUser.getDisplayName()
        );
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CurrentUserResponse register(RegisterRequest request) {

        // 校验密码规则以及两次输入是否一致
        RegistrationRules.validatePasswords(
                request.password(),
                request.confirmPassword()
        );

        // 生成密码哈希
        String passwordHash = passwordEncoder.encode(request.password());

        // 生成随机昵称，创建普通用户
        for (int i = 0; i < MAX_NICKNAME_ATTEMPTS; i++) {

            // 每次尝试创建新的对象
            AppUser user = new AppUser();
            user.setEmail(request.email());
            user.setPasswordHash(passwordHash);
            user.setDisplayName(
                    DEFAULT_NICKNAME_PREFIX + UUID.randomUUID().toString().replace("-", "")
            );

            // 身份和状态由服务端决定
            user.setSystemRole(SystemRole.USER);
            user.setStatus(AppUserStatus.ENABLED);

            try {
                int insertedRows = appUserMapper.insert(user);

                if (insertedRows != 1) {
                    throw new IllegalStateException("用户注册保存失败");
                }

                return new CurrentUserResponse(
                        user.getId(),
                        user.getEmail(),
                        user.getDisplayName(),
                        user.getAvatarUrl(),
                        user.getSystemRole()
                );
            } catch (DuplicateKeyException exception) {
                // 邮箱已被注册
                if (violatesUniqueKey(exception, USER_EMAIL_UNIQUE_KEY)) {
                    throw new BusinessException(
                            ErrorCode.CONFLICT,
                            "该邮箱已注册",
                            exception
                    );
                }

                // 只有明确的昵称冲突，才进入下一轮生成新昵称
                if (violatesUniqueKey(
                        exception,
                        USER_NICKNAME_UNIQUE_KEY
                )) {
                    continue;
                }

                throw exception;
            }
        }

        throw new BusinessException(
                ErrorCode.INTERNAL_SERVER_ERROR,
                "注册暂时失败，请稍后重试"
        );
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CurrentUserResponse getCurrentUser(Long userId) {
        // 防御性检查ID格式
        if (userId == null || userId <= 0) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "请先登录");
        }

        AppUser user = appUserMapper.selectById(userId);
        if (user == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "用户不存在，请重新登录");
        }
        if (user.getStatus() != AppUserStatus.ENABLED) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "当前账号不可用");
        }

        // 账户资料取数据库当前值，不把查询资料等同于刷新或撤销旧JWT
        return new CurrentUserResponse(
                user.getId(),
                user.getEmail(),
                user.getDisplayName(),
                user.getAvatarUrl(),
                user.getSystemRole()
        );
    }


    /**
     * 识别当前MySQL返回的指定唯一约束冲突
     *
     * @param duplicateKeyException Spring转换后的唯一约束异常
     * @param constraintName        预期的约束名称
     * @return 是否确认由指定约束引起
     */
    private boolean violatesUniqueKey(
            DuplicateKeyException duplicateKeyException,
            String constraintName
    ) {

        Throwable cause = duplicateKeyException.getMostSpecificCause();

        // 1062是MySQL的重复键错误码
        if (!(cause instanceof SQLException sqlException)
                || sqlException.getErrorCode() != MYSQL_DUPLICATE_KEY_CODE
        ) {
            return false;
        }

        String sqlExceptionMessage = sqlException.getMessage();

        if (sqlExceptionMessage == null) {
            return false;
        }

        // 兼容约束名称是否带app_user表名前缀
        return sqlExceptionMessage.endsWith("for key '" + constraintName + "'")
                || sqlExceptionMessage.endsWith(
                "for key 'app_user." + constraintName + "'"
        );


    }


}
