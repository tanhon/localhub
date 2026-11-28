---
template: doc
lang: zh
title: 候补消费失败：监听器手动确认
subtitle: 提交后 ACK，暂时失败重投，无效消息进入死信队列
file: waitlist-consumer-manual-ack
---

这一步只改监听器的确认方式和异常区分。继续复用已验证的数据库事务与事件去重。正式监听仍保持关闭。

> 现状：主队列已使用手动确认，死信另有归档消费者。下文代码用于解释从自动到手动的改造；当前分区和失败诊断请以仓库代码为准。

## A 用一次锁冲突走完整条链路

E1 到达后，监听器调用 `handle()`。假设更新 MySQL 时发生锁冲突，事务先回滚。监听器用本次投递编号拒绝消息，并允许重入队。RabbitMQ 根据主队列策略延迟重投。如果第二次提交成功，就用第二次投递的编号发 ACK。

```flow
接收 E1 -> 调用事务 Service
调用事务 Service -> ACK: 事务已提交或已处理
调用事务 Service -> 拒绝并允许重入: 事务失败且可再尝试
拒绝并允许重入 -> 延迟重投: 未超过失败计数上限
拒绝并允许重入 -> 死信队列: 超过失败计数上限
接收 E1 -> 拒绝且不重入: 消息格式无效
拒绝且不重入 -> 死信队列: RabbitMQ 转发
```

RabbitMQ 4.4 的 quorum 队列把 `basicReject` 计入失败投递。`basicNack` 重入队不增加这个计数。这里用 `basicReject` 配合现有 `delivery-limit` 和延迟策略。[RabbitMQ：失败计数与延迟重投](https://www.rabbitmq.com/docs/quorum-queues#when-is-delivery-count-incremented)

## B 用一种明确的异常标记无效消息

新建 `com.localhub.waitlist.service.InvalidWaitlistAllocationMessageException`。它只代表消息本身无法用于这次分配，别用它包装数据库异常。

```java title="InvalidWaitlistAllocationMessageException.java"
package com.localhub.waitlist.service;

/** 表示候补分配消息无法用原内容重试 */
public final class InvalidWaitlistAllocationMessageException extends IllegalArgumentException {

    public InvalidWaitlistAllocationMessageException(String message) {
        super(message);
    }
}
```

在 [WaitlistAllocationMessageServiceImpl.java](D:/Springboot/localhub/src/main/java/com/localhub/waitlist/service/impl/WaitlistAllocationMessageServiceImpl.java:46) 导入新类。只把现有三处 `throw new IllegalArgumentException(...)` 换成新类型：参数不合法、找不到对应的分配事件、场次与原事件不一致。其他异常和 `@Transactional` 不变。

### 逐行看异常类

| 代码 | 在这里的作用 |
|---|---|
| `package com.localhub.waitlist.service;` | 放在候补服务包。事务 Service 和监听器都能导入这个类型 |
| `public final class` | `public` 允许其他包使用，`final` 表示不允许再继承这个类 |
| `extends IllegalArgumentException` | 沿用 Java 参数异常的能力，同时定义一个更具体的类型 |
| `InvalidWaitlistAllocationMessageException(String message)` | 构造器接收错误说明。构造器与类同名，不写返回类型 |
| `super(message)` | 调用父类构造器保存说明。之后可以用继承来的 `getMessage()` 读取 |

构造器参数 `message` 是**异常说明**，不是 RabbitMQ 的消息正文。类不需要另写字段或 `getMessage()`。如果删掉 `super(message)`，Java 会调用无参父类构造器。这段错误说明就不会传给父类。[JDK 21：IllegalArgumentException](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/IllegalArgumentException.html)

### `new` 和 `throw` 各做什么？

```java title="同一句 throw new 分开看"
var invalid = new InvalidWaitlistAllocationMessageException(
        "消息场次与原事件不一致"
);
throw invalid;
```

`new` 创建异常对象，不会自动中断方法。执行 `throw` 才会退出当前执行路径，把异常交给能捕获它的调用方。这个类继承自 `RuntimeException`，因此 `handle()` 不必在方法签名写 `throws`。

### 异常类怎样影响监听器的决定？

异常类不会自动检查消息。Service 在确认消息无效的分支里主动抛出这个类型。监听器按异常对象的类型匹配 `catch`，不比较异常文案。

假设 E1 的原记录指向场次 100，但消息写成 200。Service 核对失败，抛出专用异常。监听器用 `basicReject(tag, false)`，因为用同一份消息重试不会改变场次 ID。

如果消息写的是 100，但分配时数据库锁冲突，Service 不会抛专用异常。异常先让事务回滚，再进入 `catch (RuntimeException)`。监听器允许重新入队，由队列策略延迟重投。

专用异常继承 `IllegalArgumentException`，也是 `RuntimeException`。因此把专用分支放在前面。若业务分支直接捕获所有 `IllegalArgumentException`，下游方法误传参数时，也可能被当成原消息无效。

解析阶段仍可捕获普通 `IllegalArgumentException`。那一段只处理 JSON 和 UUID，没有执行分配。因此，UUID 格式错误属于明确的输入问题。

在当前链路里，异常先退出带事务的 Service。事务回滚后，异常才到监听器的 `catch`。把它转进死信队列是监听器的决定，异常对象本身不会操作 RabbitMQ。

## C 先解析，再执行，最后确认

修改 [WaitlistAllocationListener.java](D:/Springboot/localhub/src/main/java/com/localhub/messaging/consumer/WaitlistAllocationListener.java:41)。保留原来两个开关和构造器。补上这些导入，并在类里加日志字段。

```java title="新增导入和日志字段"
import com.localhub.waitlist.service.InvalidWaitlistAllocationMessageException;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;

import java.io.IOException;

// 放在 WaitlistAllocationListener 类里
private static final Logger log = LoggerFactory.getLogger(WaitlistAllocationListener.class);
```

把原监听方法替换为下面的代码。`Channel` 是 RabbitMQ 投递这条消息时使用的通道。

```java title="WaitlistAllocationListener.java · 手动确认"
@RabbitListener(
        id = "waitlistAllocationListener",
        queues = "${localhub.messaging.rabbitmq.allocation-consumer.queue}",
        ackMode = "MANUAL",
        concurrency = "1"
)
public void onMessage(Message message, Channel channel) throws IOException {
    long tag = message.getMessageProperties().getDeliveryTag();
    WaitlistAllocationMessage body;
    UUID eventId;
    try {
        body = json.readValue(message.getBody(), WaitlistAllocationMessage.class);
        if (body == null || body.eventId() == null) {
            throw new IllegalArgumentException("候补分配消息缺少事件 ID");
        }
        eventId = UUID.fromString(body.eventId());
    } catch (JacksonException | IllegalArgumentException invalid) {
        log.warn("候补分配消息格式无效，异常类型={}", invalid.getClass().getSimpleName());
        channel.basicReject(tag, false);
        return;
    }

    try {
        messageService.handle(eventId, body.sessionId());
    } catch (InvalidWaitlistAllocationMessageException invalid) {
        log.warn("候补分配消息无效，eventId={}", eventId);
        channel.basicReject(tag, false);
        return;
    } catch (RuntimeException failure) {
        log.warn("候补分配处理失败，eventId={}，异常类型={}",
                eventId, failure.getClass().getSimpleName());
        channel.basicReject(tag, true);
        return;
    }

    // 事务成功返回后，只确认本次投递
    channel.basicAck(tag, false);
}
```

`basicAck(tag, false)` 的 `false` 是「不批量」。`basicReject(tag, false)` 的 `false` 则是「不重入队」。两个参数的含义不同。

ACK 放在业务 `try/catch` 外。若发 ACK 时连接异常，不能再把它当成数据库失败去发一个 reject。数据库可能已经提交，后续重投仍由 `DONE` 防重。[Spring AMQP：手动确认配置](https://docs.spring.io/spring-amqp/reference/amqp/receiving-messages/async-annotation-driven/enable.html) · [RabbitMQ：投递编号与确认](https://www.rabbitmq.com/docs/confirms)

### 哪些失败值得重投？

判断标准是：原消息不变，过一会儿重试时，导致失败的条件是否会消失？还要确认重复执行不会多扣名额或多建订单。

| 场次 100 的处理结果 | 应怎样处理 | 原因 |
|---|---|---|
| 等锁超时，或被 MySQL 选为死锁牺牲者 | 回滚后延迟重投 | 其他事务可能很快释放锁 |
| MySQL 短暂不可用 | 有限重投 | 连接恢复后，同一消息仍可处理 |
| JSON 错误，或消息场次与原事件不一致 | 不重入，转死信 | 等待不会修正原内容 |
| SQL 写错、缺表或代码有空指针 | 排查并修复 | 重投不能修好代码或配置 |
| 没有名额、没有候补、已过预约截止时间 | 正常完成并 ACK | Service 已完成检查，没有执行失败 |

例如，E1 扣名额后写订单失败。如果事务整体回滚，下次会重新检查名额和队首。如果第一次已提交却未收到确认，重投会看到原事件为 `DONE`，不会重复分配。

当前代码仅把明确无效的消息直接转死信。其他运行时异常进入有限重投，因此 SQL 错误也可能被试几次。这是兜底，并不表示每个运行时异常都值得重试。[Spring：暂时性数据访问异常](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/dao/TransientDataAccessException.html)

## D 写完后用隔离队列验收

本机正式主队列已匹配恢复策略。死信交换机是 `localhub.deadletters`，路由键 `waitlist.allocate.failed` 绑定到候补死信队列。正式拓扑 2 项测试通过；没有向主队列发送测试消息。

- 提交成功以及重复收到 E1：两次都确认，分配只发生一次
- 首次失败后成功：观察失败计数和延迟重投，最终能确认
- 持续失败：观察 E1 进入隔离死信队列，数据库仍未标记处理成功
- 无效 JSON 或场次不匹配：拒绝且不重入队

旧集成测试监听的是容器自动 ACK。改成手动后，要改验收方式，用 Broker 的投递和队列状态，或在测试中观察手动 `basicAck`。本轮不启用正式监听，不接取消预约。
