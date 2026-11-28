---
template: doc
lang: zh
title: 候补消费者第二步：数据库提交后再确认消息
subtitle: 先在隔离队列验证监听和 ACK
file: waitlist-allocation-consumer-listener
---

业务处理 Service 已通过真实 MySQL 测试。下一步写监听器，把 RabbitMQ 的消息交给这个 Service。先用隔离队列验证，不改真实取消预约。

> 现状：监听器已经接入业务链路，现用手动 ACK。本文保留初次接入的历史示例，不能用下文配置覆盖当前监听器。

## A 一条 E1 消息怎样处理完？

假设 E1 提示场次 100 可能有空位。监听器读取 JSON，得到事件 ID 和场次 ID，再调用注入的 `WaitlistAllocationMessageService` 接口。

```flow
RabbitMQ 投递 E1 -> 监听器读取 JSON
监听器读取 JSON -> Service 事务: handle
Service 事务 -> 监听方法正常返回: MySQL 提交成功
监听方法正常返回 -> 容器发送 ACK
```

Spring AMQP 的 `AUTO` 是容器根据监听结果发确认，不是 RabbitMQ 一投递就算成功。监听器本身不加 `@Transactional`。通过 Spring 注入的 Service 调用 `handle()`，事务提交成功后调用才会返回。

若 MySQL 已提交，但 ACK 还没到 RabbitMQ，E1 可能再次送达。Service 会读到业务状态 `DONE`，直接返回。这份重复消息也可以确认。

## B 新建薄监听器

新建 `com.localhub.messaging.consumer.WaitlistAllocationListener`。下面两段是一个文件。监听器只负责解码和转交业务，不直接锁表、扣名额或写订单。

```java title="WaitlistAllocationListener.java · 条件与依赖"
package com.localhub.messaging.consumer;

import com.localhub.messaging.message.WaitlistAllocationMessage;
import com.localhub.waitlist.service.WaitlistAllocationMessageService;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

/** 接收候补分配信号并交给事务 Service */
@Component
@ConditionalOnProperty(
        prefix = "localhub.messaging.rabbitmq",
        name = {"enabled", "allocation-consumer.enabled"},
        havingValue = "true"
)
public class WaitlistAllocationListener {

    private final JsonMapper json;
    private final WaitlistAllocationMessageService messageService;

    public WaitlistAllocationListener(
            JsonMapper json,
            WaitlistAllocationMessageService messageService
    ) {
        this.json = json;
        this.messageService = messageService;
    }
```

```java title="WaitlistAllocationListener.java · 读取消息和调用 Service"
    /** 正常返回前，候补处理事务必须已经提交 */
    @RabbitListener(
            id = "waitlistAllocationListener",
            queues = "${localhub.messaging.rabbitmq.allocation-consumer.queue}",
            ackMode = "AUTO",
            concurrency = "1"
    )
    public void onMessage(Message message) {
        WaitlistAllocationMessage body = json.readValue(
                message.getBody(),
                WaitlistAllocationMessage.class
        );
        if (body == null || body.eventId() == null) {
            throw new IllegalArgumentException("候补分配消息缺少事件 ID");
        }

        messageService.handle(
                UUID.fromString(body.eventId()),
                body.sessionId()
        );
    }
}
```

`Message` 是 AMQP 原始消息。发送器用 `JsonMapper` 写入 JSON，这里用同一组件把字节读成 `WaitlistAllocationMessage`。场次校验和去重继续由 Service 负责。不要捕获异常后只记日志再返回，否则容器会把失败当作成功。

## C 为什么不默认监听正式队列？

`application.yml` 已配置正式队列名 `localhub.waitlist.allocate`。候补监听和发布 Job 默认关闭。`application-local.yml` 只开启 RabbitMQ 基础设施，不会顺带开启这两个任务。测试单独开启监听，并用随机队列名覆盖默认值。

`concurrency = "1"` 先固定一个消费者，便于观察每次投递和确认。数据库去重不能依赖只有一个消费者；两线程同时处理 E1 的测试已经通过。之后再提高监听并发。

监听抛异常与进程断线是两类失败。默认失败重入队可能反复投递一条坏消息。本轮只验证正常确认链路。正式接入前，还要定下有界重试和失败消息的保存去向。

## D 这次验证了什么？

本轮 8 项测试通过。真实 RabbitMQ 测试在事务未提交时没有观察到 ACK。两次投递同一事件后，两次都确认成功，但只调用一次名额分配方法。测试在监听停止后检查隔离队列为空。

ACK 测试用替身控制分配方法的暂停时机。事务、事件状态更新和消息确认均走真实链路。实际创建预约、扣减名额和失败回滚，由同轮 MySQL 业务用例验证。

[Spring AMQP：监听器方法参数](https://docs.spring.io/spring-amqp/reference/amqp/receiving-messages/async-annotation-driven/enable-signature.html) · [监听容器确认模式](https://docs.spring.io/spring-amqp/reference/amqp/containerAttributes.html)
