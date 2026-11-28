---
title: 正式接入第一步：用代码声明 RabbitMQ 拓扑
subtitle: 先建立候补分配的消息通道，保留现有业务处理
file: rabbitmq-formal-topology
template: doc
lang: zh
---

> 现状：拓扑之后已接入发布、候补消费和死信归档。本文记录早期单队列声明示例；启用业务链路以第二版路线为准。

## A 这一步要完成什么？

**用配置类说明交换机、队列和绑定关系。** 配置类已由你写入项目，2026-11-06 完成了本页 E 节中的定向验证。

先看之后要跑通的场景：用户取消预约，名额恢复，系统发出“这个场次可能有名额”的信号。

```flow LR
Outbox发送器 -> localhub.events: 发布分配信号
localhub.events -> localhub.waitlist.allocate: 路由键 waitlist.allocate
localhub.waitlist.allocate -> 候补分配消费者: 后续接入
```

这张图是目标路径，不是当前已经接通的业务。当前 Outbox 还没有向正式 RabbitMQ 队列发布事件。

这一轮只建立中间的消息通道。暂不改取消预约、allocateOne()、Outbox 状态或现有轮询。

## B 新建配置类，完整代码如下

在以下位置创建文件：

`D:/Springboot/localhub/src/main/java/com/localhub/messaging/config/RabbitMqTopologyConfiguration.java`

```java title="RabbitMqTopologyConfiguration.java · 实现参考"
package com.localhub.messaging.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 声明正式业务使用的RabbitMQ消息通道
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
        prefix = "localhub.messaging.rabbitmq",
        name = "enabled",
        havingValue = "true"
)
public class RabbitMqTopologyConfiguration {

    public static final String EVENTS_EXCHANGE = "localhub.events";
    public static final String ALLOCATION_QUEUE = "localhub.waitlist.allocate";
    public static final String ALLOCATION_ROUTING_KEY = "waitlist.allocate";

    /**
     * 将交换机、队列和绑定作为一组声明交给RabbitAdmin
     */
    @Bean
    public Declarables waitlistAllocationTopology() {
        DirectExchange exchange = new DirectExchange(
                EVENTS_EXCHANGE,
                true,
                false
        );

        Queue queue = QueueBuilder.durable(ALLOCATION_QUEUE)
                .quorum()
                .build();

        Binding binding = BindingBuilder.bind(queue)
                .to(exchange)
                .with(ALLOCATION_ROUTING_KEY);

        return new Declarables(
                exchange,
                queue,
                binding
        );
    }
}
```

这里的 Queue 来自 `org.springframework.amqp.core`，不是 Java 集合中的 `java.util.Queue`。

## C 沿着方法看每一步为什么存在

### 配置类与开关

`@Configuration` 让 Spring 识别配置类。`@Bean` 将方法返回的对象注册到容器。

`proxyBeanMethods = false` 关闭配置类方法代理。当前方法没有通过调用其他 Bean 方法获取依赖，因此不需要这层代理。

`@ConditionalOnProperty` 要求配置项明确为 true，才启用这个类。未配置时默认不匹配，不会注册这一组声明。

这个开关目前只控制拓扑声明。它不关闭 Spring Boot 的 RabbitMQ 自动配置，也不保证其他组件不会建立连接。

以后新增发送器和消费者时，再让对应组件遵守相同开关。当前不要把它理解为已经实现的完整迁移开关。

### 三个常量

交换机名、队列名和路由键各有自己的职责。发送器填写交换机和路由键，消费者监听队列。

集中声明可以避免两边拼写不一致。当前放在本配置类即可，不新增常量管理框架。

### 创建交换机

`DirectExchange` 按路由键精确匹配绑定。本轮只有一类候补分配信号，不需要使用通配规则。

构造器中的 true 表示交换机持久化，false 表示不自动删除。持久化让交换机定义在正常重启后仍保留，不表示业务已被处理。

### 创建队列

`durable()` 指定持久化队列，`quorum()` 指定队列类型为 quorum。它面向重视数据安全的任务处理场景。

当前单节点能用于开发学习，但没有节点级容错能力。以后有多个节点，还需检查该队列实际副本数与部署方式。

实验队列采用 classic，这里采用新的正式名称，不对旧队列原地修改类型。已有同名队列若参数不同，声明会报不兼容错误。

队列类型本身不能替代发送确认、消费确认和幂等。失败消息恢复策略也要在接入真实业务前补齐。

### 创建绑定并返回 Declarables

`bind(queue).to(exchange).with(...)` 对应之前在管理界面执行的绑定操作。

`Declarables` 将这三个声明放在一起，方便 RabbitAdmin 发现。它不是数据库事务，也不表示三次远程声明具有整体回滚能力。

声明已有且属性相同的对象通常可以重复执行，不会每次启动都新建一套不同名字的对象。

## D 在本地配置中启用

在现有 `D:/Springboot/localhub/src/main/resources/application-local.yml` 末尾添加：

```yaml title="application-local.yml · 新增内容"
localhub:
  messaging:
    rabbitmq:
      enabled: true
```

这是自定义业务配置，与已有的顶层 spring 配置并列。若你写入前已新增 localhub 节点，请合并进去，不要重复声明同名顶层节点。

原有 `spring.rabbitmq` 连接配置保持不变。已有 AMQP 起步依赖也不需要重复添加。

不添加消费者，不发送伪造的正式业务消息，也不关闭已有候补转正 Job 和 Outbox Job。

## E 写完后怎样确认生效？

Spring Boot 已提供默认 RabbitAdmin。它会发现当前上下文中的 Declarables，并在首次建立连接时声明其中的对象。

**仅启动应用，不一定立即建立 RabbitMQ 连接。** 如果还没有发送器、消费者或其他连接操作，管理界面暂时没出现对象，不代表配置类一定无效。

### 本轮实际发现的问题

原 localhub 节点缩进在 spring.datasource 下，YAML 能解析，但形成了错误的属性路径：

```text
错误：spring.datasource.localhub.messaging.rabbitmq.enabled
需要：localhub.messaging.rabbitmq.enabled
```

配置类查询的是第二条路径，因此原配置不会启用声明。经你允许，本轮仅将 localhub 节点移到顶层，未修改配置类逻辑。

### 2026-11-06 验证结果

新增并运行 6 项测试，全部通过，失败、错误和跳过均为 0。

| 测试 | 实际验证内容 |
|---|---|
| RabbitMqTopologyConfigurationTest：5 项 | 默认关闭、显式关闭、开启后的三个声明及属性、误缩进不生效、本地 YAML 的正确路径 |
| RabbitMqTopologyIT：1 项 | 四个后台任务关闭，连接真实 RabbitMQ，连续声明两次并查询正式队列 |

真实 RabbitMQ 还通过 CLI 核对了交换机、队列属性与绑定。没有发送或消费正式业务消息，未验证吞吐量或节点故障恢复。

验证目标是管理界面出现：

| 对象 | 预期 |
|---|---|
| 交换机 | localhub.events，direct，持久化 |
| 队列 | localhub.waitlist.allocate，quorum，持久化，Ready=0、Unacked=0、Consumers=0 |
| 绑定 | 交换机到队列，路由键 waitlist.allocate |

正式资源验证后保留，没有在测试结束时删除。现有候补与 Outbox 轮询继续保持原配置。

## F 下一步：发送成功究竟指什么？

本节当时只验证消息通道能声明。后续已经实现可靠发送并接入 Outbox。

假设发送器把分配信号发给了 localhub.events，但路由键写错，消息没有匹配任何队列。

更准确地说，发送确认由 RabbitMQ broker 返回。交换机负责计算消息应该路由到哪些队列。

**Publisher Confirm 的 ACK 不等于“至少一个队列收到了消息”。** 没有匹配队列，也是一种能完成计算的路由结果，不一定是 broker 内部处理失败。

### F1 路由键写错时，为什么还可能 ACK？

当前绑定要求路由键为 `waitlist.allocate`。假设代码误写成 `waitlist.allocat`，交换机得到的匹配队列列表为空。

下面假设已开启 Publisher Confirm、mandatory 和退回处理，且没有备用交换机：

```sequence num
发送器 -> RabbitMQ: 发布到 localhub.events，路由键误写
RabbitMQ -> 交换机路由逻辑: 查找匹配队列
交换机路由逻辑 --> RabbitMQ: 没有匹配队列
RabbitMQ -> 发送器: basic.return：NO_ROUTE，退回消息
RabbitMQ -> 发送器: basic.ack：确认已完成这次发布的处理
```

这里有两个独立的结论：路由失败，所以退回；broker 完成了这次发布的处理，所以可以给出 ACK。**收到 ACK 与收到退回可以同时发生。**

如果 mandatory=false，且没有备用交换机，无法路由的消息可以被丢弃，broker 仍然给出 ACK。只看 Confirm 会把这种情况误判为业务所需的发送成功。

对于能够路由的消息，确认条件更进一步：等待所有目标队列接受消息。持久消息进入持久队列时涉及落盘；quorum 队列涉及多数副本接受。Confirm 不是只检查网络是否连通。

RabbitMQ 将“无法路由”作为独立结果处理，也支持发布时没有订阅队列的业务。我们的候补任务要求消息进入队列，因此要把无法路由判为发布失败。

### F2 本项目怎样组合判断？

| 机制 | 判断什么 | 不表示什么 |
|---|---|---|
| Publisher Confirm | broker 是否确认这次发布 | 不单独证明消息已路由到目标队列 |
| mandatory 配合 Returns | 消息是否因没有匹配队列而被退回 | 不表示消费者已完成候补转正 |

| 实际反馈 | 本项目如何处理 |
|---|---|
| ACK，且没有退回 | 本次发布已确认，并且没有发现无法路由退回 |
| ACK，同时收到 Return | 发布不能记为成功，需要修复路由并按策略重试 |
| NACK | 没有获得发布成功确认，按策略恢复 |
| 等待超时 | 结果未知，不能直接断定消息未发送 |

ACK 且无退回不证明某个指定队列一定收到，目标队列还依赖正确的拓扑和绑定。它更不证明消费者已经完成数据库业务。

交换机不存在与路由键不匹配也不同。发送到不存在的交换机，会触发通道错误，不能当作普通 NO_ROUTE 退回处理。

[RabbitMQ：发布确认的具体时机与 Return 顺序](https://www.rabbitmq.com/docs/confirms#when-publishes-are-confirmed)

下一小步添加发送确认配置与发送服务，处理确认成功、退回、否认和超时。超时表示结果未知，需要容忍重发造成的重复。

只有发送成功判定清楚后，才设计 Outbox 的发布状态。现有 DONE 表示处理完成，不能直接将它改解释为 RabbitMQ 已接收。

### 官方参考

- [Spring AMQP：声明交换机、队列和绑定](https://docs.spring.io/spring-amqp/reference/amqp/broker-configuration.html)
- [Spring AMQP：自动声明在连接建立时执行](https://docs.spring.io/spring-amqp/reference/amqp/resilience-recovering-from-errors-and-broker-failures.html)
- [RabbitMQ：quorum 队列与故障容错条件](https://www.rabbitmq.com/docs/quorum-queues)
