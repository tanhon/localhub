package com.localhub.common.time;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * 应用时间相关依赖配置
 */
@Configuration
public class TimeConfiguration {

    /**
     * 提供使用系统默认时区的应用时钟
     *
     * @return 应用时钟
     */
    @Bean
    public Clock applicationClock() {
        return Clock.systemDefaultZone();
    }
}
