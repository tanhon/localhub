package com.localhub.auth.config;

import com.localhub.auth.service.TokenRevocationService;
import com.localhub.user.mapper.AppUserMapper;
import org.springframework.dao.DataAccessException;
import org.springframework.security.oauth2.jwt.*;

/** 默认认证立即核对账号版本，受保护的同步写入口在业务事务中核对。 */
public class AccountJwtDecoder implements JwtDecoder {
    private final JwtDecoder decoder;
    private final JwtTimestampValidator timeValidator;
    private final TokenRevocationService tokenRevocationService;
    private final AppUserMapper users;

    AccountJwtDecoder(JwtDecoder decoder, JwtTimestampValidator timeValidator,
                      TokenRevocationService tokenRevocationService, AppUserMapper users) {
        this.decoder = decoder;
        this.timeValidator = timeValidator;
        this.tokenRevocationService = tokenRevocationService;
        this.users = users;
    }

    @Override
    public Jwt decode(String rawToken) {
        return decode(rawToken, true);
    }

    Jwt decodeForTransactionalWrite(String rawToken) {
        return decode(rawToken, false);
    }

    private Jwt decode(String rawToken, boolean checkAccountNow) {
        Jwt jwt = decoder.decode(rawToken);

        Object claim = jwt.getClaims().get("jti");

        if (!(claim instanceof String tokenId)) {
            throw new BadJwtException("令牌缺少有效编号");
        }

        if (!(jwt.getClaims().get("auth_version") instanceof String version)) {
            throw new BadJwtException("令牌缺少账号版本");
        }

        boolean revoked;

        try {
            // 撤销服务先检查编号格式，再查询 Redis
            revoked = tokenRevocationService.isRevoked(tokenId);
        } catch (IllegalArgumentException exception) {
            throw new BadJwtException("令牌编号格式不正确", exception);
        } catch (DataAccessException exception) {
            // 撤销状态无法确认，交给安全过滤链返回 503
            throw new JwtException("无法查询令牌撤销状态", exception);
        }

        if (revoked) {
            throw new BadJwtException("令牌已撤销");
        }

        if (checkAccountNow) {
            try {
                Long current = users.selectEnabledAuthVersion(Long.parseLong(jwt.getSubject()));

                if (current == null || !current.toString().equals(version)) {
                    throw new BadJwtException("账号状态已变化，请重新登录");
                }
            } catch (DataAccessException exception) {
                throw new JwtException("无法查询账号令牌版本", exception);
            }
        }

        // 撤销查询需要时间，返回认证结果前需再次检查有效期
        if (timeValidator.validate(jwt).hasErrors()) {
            throw new BadJwtException("令牌已过期或尚未生效");
        }

        return jwt;
    }
}
