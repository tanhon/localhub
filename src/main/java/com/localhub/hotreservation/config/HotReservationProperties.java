package com.localhub.hotreservation.config;

import lombok.Getter;
import lombok.Setter;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/** 热点写侧独立开关；关闭开关不会解除数据库中已经生效的入口隔离。 */
@Getter
@Setter
@Component
@ConfigurationProperties("localhub.hot-reservation")
public class HotReservationProperties {
    private boolean enabled = false;
    private List<Long> sessionIds = List.of(5371L, 5375L);
    private long publishWindowMs = 5000;
    private long confirmTimeoutMs = 2000;
    private int maxPending = 5000;
    private String streamHost = "localhost";
    private int streamPort = 5552;

    /** 多个 Stream 引导节点；节点故障时可向其他节点查询元数据。 */
    private List<String> streamNodes = List.of();

    private String streamPrefix = "localhub.hot.";

    // 用于请求初始 Stream 成员数
    private int replicas = 3;
}
