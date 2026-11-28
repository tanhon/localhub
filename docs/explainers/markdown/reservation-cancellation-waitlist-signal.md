---
template: doc
lang: zh
title: 取消预约如何登记候补分配信号
subtitle: 取消、释放名额、登记 Outbox 在一个事务里
file: reservation-cancellation-waitlist-signal
---

取消预约已接通 RabbitMQ 候补转正链路，原阶段 66 项回归通过。候补轮询继续保留。当前启动方式见 D 节。

## A 从一条真实取消请求开始

假设订单 9001 对应场次 100。订单允许取消，场次里还有人在候补。取消事务先更新订单，再恢复一个剩余名额，最后写一条候补分配信号。

```flow
取消订单 -> 恢复一个名额
恢复一个名额 -> 登记候补信号: 开关打开且有人候补
登记候补信号 -> MySQL 一起提交
MySQL 一起提交 -> 发布 Job: 扫描 READY
发布 Job -> RabbitMQ 消费者: 检查当前场次并尝试转正
RabbitMQ 消费者 -> 通知 Outbox: 转正时登记通知事件
通知 Outbox -> 站内通知: 通知 Job 独立处理
```

这个场景下，HTTP 成功表示订单已取消、名额已恢复、信号已登记。后台从事务提交后才能读取信号。HTTP 请求不等消息发送或候补转正。若登记 Outbox 失败，订单和名额一起回滚。

## B 在 Outbox Service 增加登记入口

在 [OutboxEventService.java](D:/Springboot/localhub/src/main/java/com/localhub/outbox/service/OutboxEventService.java) 加一个接口方法：

```java title="OutboxEventService.java · 新接口方法"
/** 在取消事务内登记某次预约释放名额产生的信号 */
void recordWaitlistCapacityAvailable(
        Long reservationId,
        Long sessionId
);
```

[OutboxEventServiceImpl.java](D:/Springboot/localhub/src/main/java/com/localhub/outbox/service/impl/OutboxEventServiceImpl.java) 补导入 `OutboxPublishStatus` 和 `WaitlistCapacityAvailablePayload`，再增加实现。现有 Mapper 已能插入这些字段，不需要新表。

```java title="OutboxEventServiceImpl.java · 写入候补分配信号"
@Override
@Transactional(propagation = Propagation.MANDATORY)
public void recordWaitlistCapacityAvailable(
        Long reservationId,
        Long sessionId
) {
    if (reservationId == null || reservationId <= 0
            || sessionId == null || sessionId <= 0) {
        throw new IllegalArgumentException("候补分配事件参数不合法");
    }

    LocalDateTime now = LocalDateTime.ofInstant(
            clock.instant().truncatedTo(ChronoUnit.MILLIS),
            ZoneOffset.UTC
    );
    OutboxEventType type = OutboxEventType.WAITLIST_CAPACITY_AVAILABLE;
    OutboxEvent event = new OutboxEvent();
    event.setId(UUID.randomUUID().toString());
    event.setEventType(type);
    event.setDedupKey(type.getDatabaseValue() + ":" + reservationId);
    event.setPayload(jsonMapper.writeValueAsString(
            new WaitlistCapacityAvailablePayload(sessionId)
    ));
    event.setStatus(OutboxEventStatus.PENDING);
    event.setRetryCount(0);
    event.setNextRetryAt(now);
    event.setPublishStatus(OutboxPublishStatus.READY);
    event.setPublishAttemptCount(0L);
    event.setNextPublishAt(now);
    event.setCreatedAt(now);
    event.setUpdatedAt(now);

    if (outboxEventMapper.insert(event) != 1) {
        throw new BusinessException(
                ErrorCode.INTERNAL_SERVER_ERROR,
                "候补分配事件保存失败"
        );
    }
}
```

`dedupKey` 用原预约 ID。订单 9001 和订单 9002 都可能释放场次 100 的名额，它们要各有一条事件。如果用场次 ID 做去重键，第二次释放就会撞上第一条。发布和重投一直使用事件自身的 UUID。

`MANDATORY` 要求加入已经存在的取消事务。方法内只写 MySQL，不调用 RabbitMQ。[Spring：事务传播](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/tx-propagation.html)

## C 在释放成功之后调用

在 [ReservationServiceImpl.java](D:/Springboot/localhub/src/main/java/com/localhub/reservation/service/impl/ReservationServiceImpl.java:241) 的构造器末尾增加两个参数，分别赋给同名 `private final` 字段。导入 `OutboxEventService` 和 `org.springframework.beans.factory.annotation.Value`。

```java title="ReservationServiceImpl 构造器新增参数"
OutboxEventService outboxEventService,
@Value("${localhub.waitlist.capacity-events.enabled:false}")
boolean capacityEventsEnabled
```

在 `cancelReservation()` 内，放在现有 `handleReleasedCapacity(session, now)` 调用之后。保留原有事务和锁顺序。

```java title="取消事务内追加"
if (capacityEventsEnabled
        && waitlistEntryMapper.countWaitingBySessionId(session.getId()) > 0) {
    outboxEventService.recordWaitlistCapacityAvailable(
            order.getId(),
            session.getId()
    );
}
```

还持有场次锁时查询 `WAITING`，避免无候补时写无用信号。这个查询只判断有没有人正在候补。真正转正时，消费者仍会重查场次时间、名额和队首。不要在取消请求里直接调用 `allocateOne()`，也不要在事务提交前直接发送消息。

## D 开关和验收结果

当前只使用 `local`，不再有 `local-mq`。`local` 声明 RabbitMQ 拓扑，但下面三个业务开关默认关闭。要演示消息链路时显式开启。

| 演示时设为 `true` 的配置 | 职责 |
| --- | --- |
| `localhub.waitlist.capacity-events.enabled` | 取消事务登记候补信号 |
| `localhub.outbox.publication.enabled` | 发布 Job 将信号发给 RabbitMQ |
| `localhub.messaging.rabbitmq.allocation-consumer.enabled` | 监听器消费信号并尝试转正 |

端到端测试使用真实 MySQL 和 RabbitMQ，并在隔离队列中运行。没有候补时只恢复名额。Outbox 写入失败时取消和释放一起回滚。重复投递不会再次扣减名额。

发布 Job 仍逐条发送。当前主队列默认一条、每条一个消费者；本地死信归档为一条队列、四个消费者。轮询与消息处理共用 `allocateOne()`。旧综合测试 `ReservationCapacityEventIT` 仍引用 `local-mq`，复跑前需要更新其测试配置。
