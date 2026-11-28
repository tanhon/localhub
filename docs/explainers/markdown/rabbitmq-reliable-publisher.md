---
title: 可靠发送：配置确认与编写发送服务
subtitle: 正常返回表示发布已确认，不表示候补转正已完成
file: rabbitmq-reliable-publisher
template: doc
lang: zh
---

> 现状：发送器已由发布 Job 调用，独立发布状态已落库。下文保留发送阶段的示例和当时的设计讨论。

## A 先走一条正常发送流程

**发送服务只在收到 ACK 且没有退回消息时正常返回。** 被退回、NACK 或等待结果失败时抛出异常；线程中断单独向上传递。

假设后续有一条事件 E1，提示场次 100 可能出现空余名额。场次 ID 只是示例，不会在本轮写入数据库。

```sequence num
调用方 -> 发送服务: 传入 E1 和场次 100
发送服务 -> RabbitMQ: 发送 JSON，附带本次发布的关联信息
RabbitMQ -> 正式队列: 根据绑定路由消息
RabbitMQ --> 发送服务: 发布确认 ACK
发送服务 -> 发送服务: 检查有没有收到 Return
发送服务 --> 调用方: 没有退回，正常结束
```

本页展示发送服务实现。你已写入消息对象、发送器和三项发送配置；没有改 Outbox 与现有后台任务。

## B 先补发送配置

打开 `D:/Springboot/localhub/src/main/resources/application.yml`。

在已有的 spring.rabbitmq 节点下增加三个配置项，保留原来的连接信息：

```yaml title="application.yml · 合并到已有节点"
spring:
  rabbitmq:
    # 原有host、port、username、password、virtual-host保持不变
    publisher-confirm-type: correlated
    publisher-returns: true
    template:
      mandatory: true
```

不要另建第二个 spring 或 rabbitmq 节点，也不要用这段内容覆盖整个配置文件。

| 配置 | 在这条流程中解决什么问题 |
|---|---|
| publisher-confirm-type: correlated | 把确认结果与某一次发布关联起来 |
| publisher-returns: true | 让客户端接收 broker 退回的消息 |
| template.mandatory: true | 无法路由到队列时，请求 broker 退回消息 |

三项要配合使用。mandatory 发出退回要求，publisher-returns 让客户端接收反馈，correlated 支持逐次判断发布结果。

这些属性已与本项目 Spring Boot 4.1.1 的配置元数据核对。没有新增依赖，也不配置 RabbitTemplate 的自动重试；重试由后续可靠投递流程管理。

## C 新建消息对象

文件位置：

`D:/Springboot/localhub/src/main/java/com/localhub/messaging/message/WaitlistAllocationMessage.java`

```java title="WaitlistAllocationMessage.java · 完整代码"
package com.localhub.messaging.message;

/**
 * 提示某个场次可能存在需要分配的空余名额
 *
 * @param eventId 稳定的业务事件ID，重复发布同一事件时保持不变
 * @param sessionId 需要重新检查名额的场次ID
 */
public record WaitlistAllocationMessage(
        String eventId,
        Long sessionId
) {
}
```

使用 record 保存两个不可变字段。JSON 中分别是 eventId 与 sessionId，后续消费者据此定位事件和场次。

消息表达的是“请重新检查”，不是“已经保证能转正一人”。消费者仍要在数据库事务内检查资格与剩余名额。

## D 新建发送服务：先写类结构

文件位置：

`D:/Springboot/localhub/src/main/java/com/localhub/messaging/publisher/WaitlistAllocationPublisher.java`

将本节的导入和类结构写入文件。再把 E 节 publish() 和 F 节 awaitConfirmation() 放进类内部。

```java title="WaitlistAllocationPublisher.java · 包名与导入"
package com.localhub.messaging.publisher;

import com.localhub.messaging.config.RabbitMqTopologyConfiguration;
import com.localhub.messaging.message.WaitlistAllocationMessage;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
```

```java title="WaitlistAllocationPublisher.java · 类结构"
/**
 * 发布候补分配信号，并检查发送确认与退回结果
 */
@Component
@ConditionalOnProperty(
        prefix = "localhub.messaging.rabbitmq",
        name = "enabled",
        havingValue = "true"
)
public class WaitlistAllocationPublisher {

    private static final long CONFIRM_TIMEOUT_SECONDS = 5L;

    private final RabbitTemplate rabbitTemplate;
    private final JsonMapper jsonMapper;

    /** 注入消息发送工具和应用的JSON转换组件 */
    public WaitlistAllocationPublisher(
            RabbitTemplate rabbitTemplate,
            JsonMapper jsonMapper
    ) {
        this.rabbitTemplate = rabbitTemplate;
        this.jsonMapper = jsonMapper;
    }

    // 在这里加入E节的publish()和F节的awaitConfirmation()
}
```

RabbitTemplate 负责通信，JsonMapper 将消息对象转成 JSON。复用 Spring Boot 已提供的组件，不自己创建连接或配置另一套 JSON 工具。

发送器沿用拓扑配置的开关。开关关闭时，不注册这个发送器；依赖它的投递调度也要在后续使用相同开关。

## E publish()：检查、构造消息、发送

```java title="加入发送器类内 · publish()"
/**
 * 发布信号，正常返回表示已确认且没有无法路由退回
 *
 * @param signal 待发布的候补分配信号
 * @throws InterruptedException 等待确认时当前线程被中断
 */
@Transactional(propagation = Propagation.NEVER)
public void publish(
        WaitlistAllocationMessage signal
) throws InterruptedException {
    if (signal == null
            || signal.eventId() == null || signal.eventId().isBlank()
            || signal.sessionId() == null || signal.sessionId() <= 0) {
        throw new IllegalArgumentException("分配信号的事件ID和场次ID不合法");
    }

    MessageProperties properties = new MessageProperties();
    properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
    properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
    properties.setMessageId(signal.eventId());

    Message message = new Message(
            jsonMapper.writeValueAsBytes(signal),
            properties
    );
    CorrelationData correlation = new CorrelationData(UUID.randomUUID().toString());

    rabbitTemplate.send(
            RabbitMqTopologyConfiguration.EVENTS_EXCHANGE,
            RabbitMqTopologyConfiguration.ALLOCATION_ROUTING_KEY,
            message,
            correlation
    );

    awaitConfirmation(correlation);
}
```

### 为什么明确构造 Message？

Message 是“正文的字节数组＋消息属性”。writeValueAsBytes() 生成 UTF-8 JSON 字节，contentType 明确声明正文格式。

我们已经完成 JSON 转换，因此使用 send()。暂不依赖默认 SimpleMessageConverter 去转换 record，也不重复把 JSON 字符串序列化一次。

PERSISTENT 表达持久消息要求。它需要配合队列类型和发布确认，不能单靠这个属性宣称消息永不丢失。

### eventId 与 CorrelationData 的 ID 为什么不同？

| 标识 | 重发 E1 时怎样变化 | 用途 |
|---|---|---|
| eventId 与 messageId | 保持 E1 不变 | 标识同一次业务事件，供消费去重 |
| CorrelationData.id | 每次发布生成一个新 UUID | 将本次返回结果与本次发布关联 |

CorrelationData 是这次发布的结果容器，不是数据库消费记录。创建 UUID 只是生成关联编号，不会自动提供幂等能力。

### 为什么使用 Propagation.NEVER？

等待 broker 反馈属于网络操作。若在持有数据库锁的事务内等待，其他请求就可能跟着等锁。

NEVER 表示不创建事务，并拒绝加入已有事务。它用于及早发现错误调用：已有数据库事务中调用发送器时，Spring 抛出异常，而不是继续持锁发送。

这个约束依赖通过注入的 Spring 代理调用 publish()。不要通过手动 new 或类内自调用绕过它。

后续的 Outbox 流程要采用“短事务领取 → 事务外发布 → 短事务记录结果”。本轮只建立中间的发布组件，尚未实现领取和完成登记。

## F awaitConfirmation()：等待并判断结果

```java title="加入发送器类内 · awaitConfirmation()"
/** 等待当前发布的结果，同时检查无法路由退回 */
private void awaitConfirmation(
        CorrelationData correlation
) throws InterruptedException {
    try {
        CorrelationData.Confirm confirm = correlation.getFuture().get(
                CONFIRM_TIMEOUT_SECONDS,
                TimeUnit.SECONDS
        );

        if (correlation.getReturned() != null) {
            throw new AmqpException("消息无法路由到队列，本次发布不能记为成功");
        }
        if (!confirm.ack()) {
            throw new AmqpException("没有获得本次发布的成功确认");
        }
    } catch (TimeoutException | ExecutionException e) {
        throw new AmqpException("等待发布确认失败，发送结果未知", e);
    }
}
```

### getFuture().get() 在等待什么？

getFuture() 返回一个未来结果容器，类型为 CompletableFuture。发送消息时，broker 的确认通常尚未回来。

get(5, SECONDS) 让当前调用线程等待结果，最多等待指定时长。结果已到达就立即继续，不必等满五秒。

五秒是学习默认值，仅限制这一段等待。连接建立与 send() 本身也可能等待，因此它不是整个方法严格五秒结束的保证。

### 为什么单独考虑线程中断，而不是线程的其他问题？

**中断通常表达“请停止当前任务”，因此需要与发送失败区别处理。** 其他问题也在处理，只是处理位置与方式不同。

若想一起区分中断与领取到期恢复，可阅读[领取机制专题](../html/outbox-publication-claims.html)中的 E 节。

先看一个具体场景：发送线程正在等待 RabbitMQ 的确认。此时关闭逻辑调用线程池的 shutdownNow()，尝试中断正在执行的任务。

get() 的等待可以响应中断，抛出 InterruptedException。发送器将它向上传递，后续调度层捕获后恢复中断标记，并结束本轮任务。

若捕获后只记录“发送失败”，再继续处理下一条，就会忽略停止请求。若转为普通重试，关闭期间还可能继续发送。

| 当前遇到的问题 | 负责处理的机制 |
|---|---|
| 等待线程被要求中断 | InterruptedException 向上交给任务控制层 |
| broker 迟迟没有反馈 | TimeoutException，结束本次等待，结果未知 |
| 确认 Future 异常结束 | ExecutionException，保留异常原因并向上传递 |
| 通信失败、退回或 NACK | 通信异常或发送结果检查，不记为成功 |
| 多线程重复处理同一事件 | 消费侧事务、状态和唯一约束，不靠捕获中断解决 |
| 线程池拥堵或数据库锁等待 | 在调度、并发协议和监测层处理 |

这里的 get() 明确声明可能抛出中断、超时和执行异常，代码分别处理这些情况。中断不是所有线程问题的总入口，也不是程序随机“坏掉”。

下面是未来调度层的处理示意，当前尚未新增该 Job：

```java title="任务控制层 · 处理方式示意"
try {
    publisher.publish(signal);
} catch (InterruptedException e) {
    Thread.currentThread().interrupt();
    return; // 结束当前任务，不继续处理下一条
}
```

某些阻塞方法抛出 InterruptedException 时会清除中断标记。若选择捕获并在本层结束任务，就恢复标记，让更外层知道停止请求。当前发送器选择向上抛出，所以不需要在发送器里再捕获一次。

中断是协作信号，不会强制终止任意 Java 代码，也不会撤销已发往 RabbitMQ 的消息。收到停止请求时，发布结果仍可能未知，后续恢复要依赖持久事件与幂等。

[Java 21：CompletableFuture.get() 的异常约定](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/CompletableFuture.html#get(long,java.util.concurrent.TimeUnit)) · [Java 21：线程中断](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/Thread.html#interrupt())

### 为什么等待后才检查 Return？

刚调用 send() 就立即检查，反馈可能尚未到达，null 不能证明没有退回。

在开启 correlated confirms 和 returns、并使用唯一关联 ID 时，Spring 保证退回信息先于确认 Future 完成而记录。等待得到确认后，再读取本次关联对象中的 Return。

当前代码不额外注册 ReturnsCallback，避免重复维护两套结果状态。

读取退回结果的正确 API 是 getReturned()。你当前的写法正确，本页已修正先前示例中的 getReturn() 拼写。

项目使用 Spring AMQP 4.1.1，Confirm 是 record，因此读取 confirm.ack()。旧教程中的 isAck() 已被标记为待移除 API。

### 各种结果怎样离开方法？

| 情况 | 当前行为 | 后续调用方应理解为 |
|---|---|---|
| ACK 且无 Return | 正常返回 | 发布已确认，不代表消费者已完成 |
| 收到 Return | 抛 AmqpException | 路由存在问题，不能记为成功 |
| NACK | 抛 AmqpException | 没有获得成功确认，需要恢复处理 |
| 等待超时或 Future 异常 | 抛带原因的 AmqpException | 结果未知，重发必须容忍重复 |
| send() 通信失败 | 异常继续向上传递 | 不记录发布成功，不能一概认定未送达 |
| 线程中断 | InterruptedException 向上传递 | 调度层恢复中断状态并结束任务 |

这个方法不会自己无限重试，也不吞掉异常后返回成功。后续投递 Job 捕获中断时，应恢复中断状态并退出，而不是继续下一条。

ACK 且无 Return 表明未发现无法路由退回，不是对某个指定队列或消费者结果的完整证明。目标队列还依赖正确的绑定。

## G 测试结果与下一部分

### 2026-11-06：21 项新测试通过

| 测试类 | 数量 | 验证内容 |
|---|---|---|
| WaitlistAllocationPublisherTest | 18 | JSON 与属性、ACK、Return 加 ACK、NACK、异常、超时、中断、稳定事件ID与不同发布ID、参数和开关 |
| WaitlistAllocationPublisherIT | 3 | 真实路由与 JSON、真实 NO_ROUTE 加 ACK、数据库事务内禁止发送 |

中断用例创建真实工作线程，使用未完成的 Future 和线程信号协调，然后发出中断并验证异常传播。超时用例模拟等待超时，不让每次测试都真实等待五秒。

真实测试重定向到每个用例独有的持久化 quorum 队列和交换机，保留真实消息构造、发送、确认与退回判断。临时资源测试后删除，没有向正式队列遗留业务信号。

测试后检查：正式队列的 Ready、Unacked、Consumers 都为 0；没有残留的本轮临时队列或交换机。

这些结果验证当前发送器的正确性，不是吞吐量或多节点故障恢复测量。

### 本轮改动范围

你写的开关前缀是 localhub.messaing.rabbitmq。经你授权，只将该处修正为 localhub.messaging.rabbitmq；未修改发送判断逻辑。

另新增了测试，并将讲解稿中的 API 改为正确的 getReturned()。没有新增数据库表，也没有改变 Outbox 的 DONE 含义。

### 接下来：把持久事件与发送器连接起来

下一部分先设计发布状态和领取方法，不把 publish() 塞进取消预约或转正事务。

```flow LR
短事务领取事件 -> 事务外发布: 提交并释放数据库锁
事务外发布 -> 短事务登记结果: ACK与Return已检查
短事务登记结果 -> 后续重试或等待消费: 按发布结果继续
```

现有 DONE 表示通知业务处理完成。新的发布状态应另行表达“尚未发布、发布中、已确认”，避免混淆 broker 接收与消费者完成。

### 发布状态保存在哪里？

**保存在 MySQL 中，作为应用自己的发布进度。** RabbitMQ 保存消息和确认协议状态，但不会维护我们数据库中每条 Outbox 事件的发布待办。

这里的领取者是后台发送任务，不是 RabbitMQ 业务消费者。领取到期不代表消息失效，单发送者模式也可以不用领取状态。完整场景见[领取标识与有效期专题](../html/outbox-publication-claims.html)。

当前 outbox_event 只有处理状态 PENDING、DONE、DEAD，还没有独立的发布状态。下面是下一步的设计说明，不是已经增加的字段。

当前可以优先在 outbox_event 中增加独立发布字段，无需复制一份相同的事件正文。若以后一个事件需要多条独立发布任务，再评估单独的发布任务表。

| 建议字段 | 表达什么 |
|---|---|
| publish_status | 尚未发布、发布中、已确认等发布进度 |
| publish_attempt_id | 本次领取标识，用于区分不同发布尝试 |
| publish_lease_until | 本次领取的有效期，超时后允许恢复处理 |
| next_publish_at | 下一次允许发布的时间，避免失败后立即无限重发 |

字段名和完整状态集合在下一步统一确定。这里不修改既有 status 枚举，也不复用通知处理的重试时间作为发布重试时间。

### 用一次发布看数据库什么时候更新

假设取消预约释放了名额，并创建事件 E1。下面 READY、PUBLISHING、CONFIRMED 是发布状态的示例名称。

```text
取消预约事务：恢复名额＋保存事件E1，发布状态READY → 提交
    ↓
领取短事务：E1改为PUBLISHING，保存领取标识和有效期 → 提交
    ↓
事务外：调用publish(E1)，等待Confirm并检查Return
    ↓
结果短事务：核对仍是本次领取，改为CONFIRMED → 提交
```

这里更新发布状态不会让候补用户直接转正。消费者后续仍要完成名额检查和预约写入。

如果领取后应用崩溃，数据库仍保留 PUBLISHING。恢复任务等领取有效期到期后，可以重新领取。

如果 RabbitMQ 已确认，但应用在登记 CONFIRMED 前崩溃，也会再次尝试发布。这会产生重复消息，需要沿用同一 eventId，并由消费者幂等处理。

只有仍持有本次领取标识的尝试才能更新结果。旧尝试的反馈迟到时，不能覆盖新尝试已经登记的进度。

CONFIRMED 是应用已持久化的发布确认进度，不是数据库与 RabbitMQ 组成了同一个事务。

### 为什么不只放在内存或 Redis？

CorrelationData 和 Future 是当前进程中的临时结果容器。应用重启后，不能靠它们找回哪些事件仍要发布。

Redis 也能保存状态，但当前业务事件保存在 MySQL。把必要的发布进度放进 Redis，会额外引入两个存储之间的写入一致性问题。

所以当前选择 MySQL 保存恢复依据，RabbitMQ 负责消息传递，内存对象负责本次等待。后续测量表明扫描或状态写入成为瓶颈时，再针对具体问题调整。

新发布任务只处理需要经 RabbitMQ 发送的事件。现有本地通知事件不能因增加字段，就被误判为等待发布。

[RabbitMQ：确认丢失后的重发与重复消息](https://www.rabbitmq.com/docs/reliability)

领取记录需要本次发布标识与超时恢复条件。否则，应用在领取后崩溃，事件可能一直停在发布中；旧尝试的迟到结果也可能覆盖新尝试。

第一条正式 MQ 链路先面向“名额释放后的候补分配”。现有通知事件继续使用原本的处理方式，不同时迁移全部事件。

新增分配事件时，还必须让旧通知 Job 的查询避开该事件类型，防止它误取走尚未接入本地处理的新事件。

### 官方参考

- [Spring AMQP：关联发布确认与退回](https://docs.spring.io/spring-amqp/reference/amqp/template.html#template-confirms)
- [Spring AMQP：Confirm record 的当前 API](https://docs.spring.io/spring-amqp/api/org/springframework/amqp/rabbit/connection/CorrelationData.Confirm.html)
- [Spring：NEVER 事务传播规则](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/annotation/Propagation.html#NEVER)
