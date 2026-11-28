package com.localhub.auth.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 认证模块使用的密码哈希配置，与JWT签名和请求认证分别处理
 */
@Configuration(proxyBeanMethods = false)
public class PasswordConfiguration {

    /**
     * 注册密码编码器，使用BCrypt默认强度
     *
     * @return 用于保存密码哈希及核验原始密码的组件
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
