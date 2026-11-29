package com.localhub.auth.config;

import com.localhub.user.mapper.AppUserMapper;
import com.localhub.auth.service.TokenRevocationService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

/**
 * 配置JWT签发组件，使用HS256对称签名
 */
@Configuration(proxyBeanMethods = false)
public class JwtConfiguration {

    /**
     * 使用服务端私有密钥创建JWT签发器
     *
     * @param secretBase64 Base64编码后的服务端密钥
     * @return 交给Spring管理的JWT签发器
     */
    @Bean
    public JwtEncoder jwtEncoder(
            @Value("${localhub.jwt.secret-base64}")
            String secretBase64
    ) {
        // 由服务端固定签名算法
        return NimbusJwtEncoder
                .withSecretKey(createSecretKey(secretBase64))
                .algorithm(MacAlgorithm.HS256)
                .build();

    }

    /**
     * 配置JWT验签和声明校验组件
     *
     * @param secretBase64 Base64编码后的服务端密钥
     * @param clock        应用时钟
     * @return 验证并解析JWT的组件
     */
    @Bean
    public AccountJwtDecoder jwtDecoder(
            @Value("${localhub.jwt.secret-base64}")
            String secretBase64,

            Clock clock,
            TokenRevocationService tokenRevocationService,
            AppUserMapper users
    ) {
        // 固定使用HS256验签
        NimbusJwtDecoder decoder = NimbusJwtDecoder
                .withSecretKey(createSecretKey(secretBase64))
                .macAlgorithm(MacAlgorithm.HS256)
                .build();

        JwtTimestampValidator timeValidator = new JwtTimestampValidator(Duration.ZERO);

        timeValidator.setClock(clock);

        // 访问令牌有过期时间
        timeValidator.setAllowEmptyExpiryClaim(false);

        // 保留框架默认校验，并补充令牌规则
        decoder.setJwtValidator(
                JwtValidators.createDefaultWithValidators(List.of(
                        timeValidator,
                        new JwtIssuerValidator("localhub"),
                        new JwtAudienceValidator("localhub-api"),
                        new JwtClaimValidator<String>(
                                "sub",
                                value -> isValidUserId(value)
                        )
                ))
        );

        return new AccountJwtDecoder(decoder, timeValidator, tokenRevocationService, users);
    }

    /**
     * 将配置中的Base64密钥转换为HS256使用的密钥对象
     *
     * @param secretBase64 Base64编码后的服务端密钥
     * @return 签发和验签共用的密钥
     */
    private SecretKey createSecretKey(String secretBase64) {
        byte[] keyBytes = Base64.getDecoder().decode(secretBase64);

        if (keyBytes.length < 32) {
            throw new IllegalStateException(
                    "JWT签名密钥至少需要32个字节"
            );
        }

        return new SecretKeySpec(keyBytes, "HmacSHA256");
    }

    /**
     *  检查令牌中的用户ID是否为合法的正数Long
     *
     * @param subject JWT中的sub声明
     * @return 能转换为正数Long时返回{@code true}
     */
    private boolean isValidUserId(String subject) {
        if (subject == null || subject.isEmpty()) {
            return false;
        }

        try {
            return Long.parseLong(subject) > 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }


}
