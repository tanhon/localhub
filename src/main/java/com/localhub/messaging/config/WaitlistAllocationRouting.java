package com.localhub.messaging.config;

import java.util.stream.IntStream;

/** 按场次 ID 把候补信号稳定地路由到一条队列 */
public record WaitlistAllocationRouting(int partitionCount) {

    public WaitlistAllocationRouting {
        if (partitionCount < 1) {
            throw new IllegalArgumentException("候补分片数至少为 1");
        }
    }

    //  对多个队列命名
    public String queueName(int partition) {
        return suffix(RabbitMqTopologyConfiguration.ALLOCATION_QUEUE, partition);
    }

    // 返回监听器应订阅的全部队列
    public String[] queueNames() {
        return IntStream.range(0, partitionCount).mapToObj(this::queueName).toArray(String[]::new);
    }

    // 返回声明队列绑定时使用的路由键
    public String routingKey(int partition) {
        return suffix(RabbitMqTopologyConfiguration.ALLOCATION_ROUTING_KEY, partition);
    }

    // 返回发送指定场次信号时使用的路由键
    public String routingKeyForSession(long sessionId) {
        return routingKey(Math.floorMod(sessionId, partitionCount));
    }

    // 命名规则：前缀加上 .1 这类的后缀
    private String suffix(String base, int partition) {
        return partition == 0 ? base : base + "." + partition;
    }

}
