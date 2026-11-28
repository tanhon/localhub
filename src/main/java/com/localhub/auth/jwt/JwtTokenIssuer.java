package com.localhub.auth.jwt;

import com.localhub.user.domain.SystemRole;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * 为已通过身份核验的用户签发访问令牌
 */
@Component
public class JwtTokenIssuer {

    // 默认有效期为15分钟
    private static final Duration ACCESS_TOKEN_TTL = Duration.ofMinutes(15);

    private final JwtEncoder jwtEncoder;
    private final Clock clock;

    /**
     * 注入签发组件和应用时钟
     *
     * @param jwtEncoder JWT签发器
     * @param clock      应用时钟
     */
    public JwtTokenIssuer(JwtEncoder jwtEncoder, Clock clock) {
        this.jwtEncoder = jwtEncoder;
        this.clock = clock;
    }


    /**
     * 根据已核验用户的ID签发访问令牌
     *
     * @param verifiedUserId 已通过凭据核验的用户ID
     * @param verifiedRole 已通过核验的用户系统角色
     * @param authVersion 核验密码时同一条账号记录上的令牌版本
     * @return 包含令牌字符串及声明信息的JWT对象，仅供服务端内部使用
     * @throws IllegalArgumentException 用户ID为空或不合法时抛出
     */
    public Jwt issueAccessToken(
            Long verifiedUserId,
            SystemRole verifiedRole,
            long authVersion
    ) {
        if (verifiedUserId == null || verifiedUserId <= 0) {
            throw new IllegalArgumentException(
                    "签发令牌需要有效用户ID"
            );
        }

        if (verifiedRole == null) {
            throw new IllegalArgumentException(
                    "签发令牌需要有效用户角色"
            );
        }

        // 确定签发时间和过期时间
        Instant issuedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant expiresAt = issuedAt.plus(ACCESS_TOKEN_TTL);

        // 令牌中的声明信息
        String tokenId = UUID.randomUUID().toString();

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer("localhub")
                .subject(verifiedUserId.toString())
                .audience(List.of("localhub-api"))
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .id(tokenId)
                .claim("auth_version", Long.toString(authVersion))
                .claim("roles", List.of(verifiedRole.name())) // name()取得枚举常量名称，如ADMIN
                .build();

        return jwtEncoder.encode(
                JwtEncoderParameters.from(claims)
        );

    }


}
