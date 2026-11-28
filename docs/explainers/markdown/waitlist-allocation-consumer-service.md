---
template: doc
lang: zh
title: 候补消费者第一步：同一条消息只尝试分配一次
subtitle: 先写数据库处理方法，再接 RabbitMQ 监听和 ACK
file: waitlist-allocation-consumer-service
---

先写候补信号的事务处理 Service。LocalHub 共用同一个 MySQL，第一版用原 Outbox 行记录处理结果，无需新增消费去重表。

> 现状：真实主监听器已调用本服务。MySQL 事务、原 Outbox 行和候补分配锁仍是业务去重依据。

## A 同一场次的两个名额，为什么不能只靠订单查重？

假设场次 100 还有两个名额，小陈和小林都在候补。一条名额释放信号 E1 送到消费者。消费者帮小陈转正，数据库提交后，进程在确认消息前退出。RabbitMQ 再把 E1 送来时，队首已经变成小林。小林没有订单，原有的订单查重不会拦住这次分配。

要防止重复处理，先按 `eventId` 查 E1。第一份消息把「最多转正一人」和「E1 已处理」一起提交。第二份 E1 看到 `DONE` 就返回。小林仍可由另一条有效信号或原有兜底轮询处理。

```flow
E1 到达 -> 锁定 E1 的 Outbox 行
锁定 E1 的 Outbox 行 -> {业务状态}
{业务状态} -> 调用 allocateOne: PENDING
{业务状态} -> 直接返回: DONE
{业务状态} -> 拒绝处理: DEAD
调用 allocateOne -> 写业务 DONE: 正常返回
写业务 DONE -> 一起提交: 业务变更和处理记录
```

## B 让加锁查询也读出业务状态和正文

修改 [OutboxEventMapper.java](D:/Springboot/localhub/src/main/java/com/localhub/outbox/mapper/OutboxEventMapper.java:253) 中已有的 `selectPublicationForUpdate()`。保留 `@Options`、方法签名和原有过滤条件，只在查询列加 `status`、`payload`。

```sql title="selectPublicationForUpdate() 查询语句"
SELECT id, status, payload,
       publish_status AS publishStatus,
       publish_attempt_count AS publishAttemptCount,
       publish_last_error AS publishLastError
FROM outbox_event
WHERE id = #{eventId}
    AND event_type = 'WAITLIST_CAPACITY_AVAILABLE'
    AND publish_status IS NOT NULL
FOR UPDATE
```

按主键锁住原事件。若两份 E1 同时到达，第二份要等第一份释放这条记录，再读最新状态。锁只协调这条事件；候补顺序和场次名额仍由 `allocateOne()` 保护。

不要在这条查询上加 `publish_status = 'CONFIRMED'`。消息可能已经到达消费者，而发布 Job 还在等确认或回写 MySQL。消费者判断是否处理过，应看业务状态 `status`。

发布 Job 回写同一行时也可能等锁。消费事务只做数据库工作，不持锁等待 RabbitMQ 的确认。

## C 事务里先核对事件，再分配

先定义 [WaitlistAllocationMessageService](D:/Springboot/localhub/src/main/java/com/localhub/waitlist/service/WaitlistAllocationMessageService.java)，供后续监听器注入。接口只约定 `handle(UUID eventId, Long sessionId)`。监听器从消息中解析这两个参数。

再在 `service.impl` 下实现 `WaitlistAllocationMessageServiceImpl`。下面两段放在同一个 Java 文件。把 `@Service` 和 `@Transactional` 留在实现类。

```java title="WaitlistAllocationMessageServiceImpl.java · 依赖和事务入口"
package com.localhub.waitlist.service.impl;

import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventStatus;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.payload.WaitlistCapacityAvailablePayload;
import com.localhub.waitlist.service.WaitlistAllocationMessageService;
import com.localhub.waitlist.service.WaitlistAllocationService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Service
public class WaitlistAllocationMessageServiceImpl implements WaitlistAllocationMessageService {

    private final OutboxEventMapper events;
    private final WaitlistAllocationService allocation;
    private final JsonMapper json;
    private final Clock clock;
    public WaitlistAllocationMessageServiceImpl(
            OutboxEventMapper events,
            WaitlistAllocationService allocation,
            JsonMapper json,
            Clock clock
    ) {
        this.events = events;
        this.allocation = allocation;
        this.json = json;
        this.clock = clock;
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
```

```java title="WaitlistAllocationMessageServiceImpl.java · 核对、分配和登记"
    public void handle(
            UUID eventId,
            Long sessionId
    ) {
        if (eventId == null || sessionId == null || sessionId <= 0) {
            throw new IllegalArgumentException("候补分配消息参数不合法");
        }
        String id = eventId.toString();
        OutboxEvent event = events.selectPublicationForUpdate(id);
        if (event == null) {
            throw new IllegalArgumentException("候补分配事件不存在");
        }
        var payload = json.readValue(
                event.getPayload(),
                WaitlistCapacityAvailablePayload.class
        );
        if (payload == null || payload.sessionId() == null || payload.sessionId() <= 0) {
            throw new IllegalStateException("候补分配事件缺少合法场次");
        }
        if (!sessionId.equals(payload.sessionId())) {
            throw new IllegalArgumentException("消息场次与原事件不一致");
        }
        if (event.getStatus() == OutboxEventStatus.DONE) {
            return;
        }
        if (event.getStatus() != OutboxEventStatus.PENDING) {
            throw new IllegalStateException("候补分配事件不处于待处理状态");
        }

        // 只触发一次分配；正常返回 false 也表示这条信号已检查
        allocation.allocateOne(payload.sessionId());
        LocalDateTime now = LocalDateTime.ofInstant(
                clock.instant().truncatedTo(ChronoUnit.MILLIS),
                ZoneOffset.UTC
        );
        if (events.markDone(id, now) != 1) {
            throw new IllegalStateException("候补分配事件完成状态写入失败");
        }
    }
}
```

用数据库正文核对场次，避免拿到正确的事件 ID，却用它处理另一个场次。`markDone()` 用现有 SQL，只写业务状态，不触碰发布状态。

## D 什么情况算处理完，什么情况回滚？

| 场次 100 的检查结果 | 本次处理结果 |
|---|---|
| `allocateOne()` 返回 `true` | 新预约、候补状态、通知 Outbox 和 E1 的 `DONE` 一起提交 |
| 返回 `false`，例如已没有名额 | 本次检查完成，E1 仍记为 `DONE`，不创建订单 |
| 分配抛异常，或 `markDone()` 更新失败 | 整笔回滚，E1 不会被记成已处理 |

[allocateOne()](D:/Springboot/localhub/src/main/java/com/localhub/waitlist/service/impl/WaitlistAllocationServiceImpl.java:58) 已使用 `READ_COMMITTED`。它通过注入的 Service 调用，默认 `REQUIRED` 会加入外层事务。若把「分配」改成独立提交，最后写 `DONE` 失败时就无法撤销已创建的订单。[Spring：REQUIRED 传播](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/tx-propagation.html#tx-propagation-required)

`DONE` 表示**这条信号已经处理**，不保证一定有人转正。下一次名额释放要写一条新事件，不要重新打开 E1。

## E 写完先测数据库，再挂监听器

用两个名额、两名候补发同一个 E1 两次。断言最多一名转正，剩余名额只减一次。再模拟写 `DONE` 失败，验证订单、名额、候补和通知事件全部回滚。最后确认无名额时会记 `DONE`，不会产生预约。

下一小步再接监听器：让 `handle()` 提交后正常返回，由 Spring AMQP 容器发消费 ACK。若提交后、ACK 前断线，重投会走上面的 `DONE` 分支。监听器还要处理失败重投，不能把数据库异常吞掉后确认成功。[Spring AMQP：监听器确认模式](https://docs.spring.io/spring-amqp/reference/amqp/containerAttributes.html)

这一轮不启用消费、不改取消预约，也不关闭原有轮询。
