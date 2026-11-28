---
template: doc
lang: zh
title: 候补转正：三条队列怎样并行工作
subtitle: 按场次分流，继续用 MySQL 保证名额和幂等
file: waitlist-allocation-partitions
---

本文的三条主队列是历史实验配置。仓库当前默认一条主队列、每条一个主消费者，仍可按场次分片。后续每队列两个消费者的历史实验见[同队列复测](../html/waitlist-allocation-routing-qa.html)。

## A 一次取消怎样找到对应队列

用户取消场次 100 的预约后，发布 Job 从 Outbox 取出分配信号。发布器用 `场次 ID % 3` 得到余数 1，把信号发到队列 `.1`。场次 101 的信号进入 `.2`，不必等场次 100 处理完。

```flow LR
发布 Job -> Direct 交换机: 根据场次计算路由键
Direct 交换机 -> 原队列: 余数 0
Direct 交换机 -> 队列 .1: 余数 1
Direct 交换机 -> 队列 .2: 余数 2
原队列 -> 消费者 0
队列 .1 -> 消费者 1
队列 .2 -> 消费者 2
```

```java src=src/main/java/com/localhub/messaging/config/WaitlistAllocationRouting.java lines=15-32
```

## B 分流和数据库分别保证什么

同一配置下，场次 100 的新信号总会进入同一条队列。Spring AMQP 的 Direct 容器按每条队列解释 `concurrency`。对照实验设为 `1`，所以三条队列共有三个消费者。 [Spring AMQP：监听并发](https://docs.spring.io/spring-amqp/reference/amqp/listener-concurrency.html)

消费者先通过事件行锁和 `DONE` 状态识别重复消息。需要转正时，MySQL 的场次锁保护名额，查询决定候补队首。事务提交后才 ACK。候补顺序由数据库判断，重投消息不要求按原顺序送达。

同一个热门场次仍在一条队列上。不同场次如果余数相同，也会共用消费者。增加队列不能让一个热门场次的名额处理自动加速。

## C 本地实测：排好队之后，多久能处理完

使用真实 MySQL、RabbitMQ 和隔离队列。两个模式各预热一次，各测三轮。每轮有 60 个不同场次，每个场次一条分配信号，另外重投其中一条。

```chart bar horizontal unit=事件/秒
单队列、单消费者 | 53.3
三队列、三个消费者 | 89.4
```

| 模式 | 各轮耗时（ms） | 中位耗时（ms） |
| --- | --- | --- |
| 单队列、单消费者 | 1502、1049、1126 | 1126.3 |
| 三队列、三个消费者 | 683、671、655 | 671.5 |

从启动监听器计时，直到数据库中的 60 条事件都变成 `DONE`。结果包括监听器启动和转正事务，不包括 HTTP 取消、Outbox 发布或生成站内通知。每轮结束检查订单、名额和通知事件数量。并发预热另用线程信号确认三个消费者都能同时进入处理。

```powershell title="单独复跑吞吐量测试"
mvn '-Dtest=ReservationCapacityEventIT#compareOneAndThreeConsumersUsingRealAllocations' test
```

## D 启动和切换

当前使用 `local`，业务开关需单独开启。复现三分片时，将 `localhub.messaging.rabbitmq.allocation-partitions` 设为 `3`。复跑旧综合测试前先处理其中的 `local-mq` 配置依赖。各主分区共用死信队列，恢复策略要覆盖所有启用的主分区。

```powershell title="在新的本地 RabbitMQ 上复用恢复策略"
$policy = '{"dead-letter-exchange":"localhub.deadletters","dead-letter-routing-key":"waitlist.allocate.failed","dead-letter-strategy":"at-least-once","delayed-retry-max":10000,"delayed-retry-min":2000,"delayed-retry-type":"failed","delivery-limit":3,"overflow":"reject-publish"}'
$pattern = '^localhub[.]waitlist[.]allocate([.][1-9][0-9]*)?$'
$policy | docker exec -i localhub-rabbitmq sh -c 'read -r definition; exec rabbitmqctl set_policy -p / --apply-to quorum_queues localhub-waitlist-allocation-recovery "$1" "$definition"' sh $pattern
```

策略不匹配 `.dlq`，避免死信队列套用主队列的重试规则。[RabbitMQ：Quorum 队列](https://www.rabbitmq.com/docs/quorum-queues)

原队列保留，升级后仍可消费旧消息。之后若要改变分片数，应先停发并排空旧队列，再统一切换。混用分片配置时，同一场次可能进入不同队列。

## E 正式代码：算路由、声明队列、监听消息

`WaitlistAllocationRouting` 是项目自己写的 `record`。它保存分片数 `partitionCount`，Java 自动生成 `partitionCount()`。不带参数列表的构造器用来检查分片数至少为 1。分片数来自 YAML，由 `@Bean` 方法创建并交给 Spring 管理。

`queueNames()` 可以按普通循环读：从 `0` 遍历到 `partitionCount - 1`，依次调用 `queueName(i)`，把结果放进 `String[]`。`IntStream.range` 不包含右端点。`this::queueName` 相当于 `i -> this.queueName(i)`。`String[]::new` 负责按所需长度创建字符串数组。

| 类型 | 在场次 100 的例子里做什么 |
| --- | --- |
| `WaitlistAllocationRouting` | 算出路由键 `waitlist.allocate.1`，也提供实际队列名 `localhub.waitlist.allocate.1` |
| `DirectExchange` | 表示交换机 `localhub.events`，按路由键精确匹配绑定 |
| `QueueBuilder` / `Queue` | 前者负责拼装参数，后者描述 Broker 上的队列；这里不是 Java 集合里的 `Queue` |
| `BindingBuilder` / `Binding` | 前者负责组装规则，后者表示 `localhub.events` 用 `waitlist.allocate.1` 连接到 `.1` 队列 |
| `Declarable` / `Declarables` | 前者是单项声明的共同类型，后者把交换机、队列、绑定打包成一组 |
| `AmqpAdmin` / `RabbitAdmin` | 前者是管理接口，后者是 RabbitMQ 实现；实际向 Broker 发出声明的是管理组件 |

Java 里的 `build()` 只得到描述对象。真正的队列在 RabbitMQ 上，由 `RabbitAdmin` 根据声明创建。[Spring AMQP：声明交换机、队列和绑定](https://docs.spring.io/spring-amqp/reference/amqp/broker-configuration.html)

发布时，`WaitlistAllocationPublisher` 把算出的路由键和消息交给 `RabbitTemplate`。`WaitlistAllocationMessage` 是我们自己的业务消息体，只带事件 ID 和场次 ID。Spring 的 `Message` 则装有序列化后的正文和消息属性。

接收时，`@RabbitListener` 的 `#{@waitlistAllocationRouting.queueNames()}` 会调用该 Bean 的方法，取得队列名数组。`DirectMessageListenerContainer` 是 Spring 管理消费者的组件。它按队列建立订阅，收到消息后才调用 `WaitlistAllocationListener.onMessage()`。

`DirectExchange` 的 Direct 说的是路由规则；`DirectMessageListenerContainer` 的 Direct 说的是回调方式。当前容器从配置读取每队列消费者数。业务代码只有一个监听方法，每个订阅都调用这个方法。[Spring AMQP：监听并发](https://docs.spring.io/spring-amqp/reference/amqp/listener-concurrency.html)

## F 测试代码：怎样让三个消费者同时到场

`RabbitListenerEndpointRegistry` 是监听容器的登记表。测试用 `@RabbitListener` 的 ID 找到实际容器，换成临时队列，再手动启动。`setAfterReceivePostProcessors` 加入一个收件后的回调，回调发生在业务方法之前。

假设原队列先收到消息。它先把自己的队列名加入 `enteredQueues`，再把门闩计数从 3 减到 2，然后等在 `await()`。第二条队列让计数变成 1，第三条队列让计数变成 0。到这时，三个回调才能一起继续。

| 类型或变量 | 在这段测试里做什么 |
| --- | --- |
| `ConcurrentHashMap.newKeySet()` | 创建线程安全的 `Set`。`add(queueName)` 只有第一次加入才返回 `true` |
| `CountDownLatch allPartitionsEntered` | 等三个不同的队列都到达。相同队列重复收到消息不会再次给这个门闩减一 |
| `AtomicInteger overlaps` | 用 `incrementAndGet()` 安全记录有几个回调在超时前通过门闩 |
| `CountDownLatch deliveries` | 数收到的投递，包含重投。它不表示业务已经提交，也不表示已经 ACK |

门闩有五秒等待上限。若始终只有一个回调能推进，第一个等不到另外两个，测试就无法得到三次成功放行。这段会合只用于并发预热检查，不加入正式计时。[Java 21：CountDownLatch](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/CountDownLatch.html)

## G 测试代码：怎样准备消息和测耗时

| 类型或方法 | 在这段测试里做什么 |
| --- | --- |
| `AllocationFixture` | 测试内部的 `record`，把场次 ID、候补记录 ID、事件 ID 放在一起，方便断言和清理 |
| `MessageBuilder` | 用链式调用把 JSON 字节、消息类型、持久化属性和消息 ID 拼成 Spring 的 `Message` |
| `RabbitTemplate` | 把准备好的消息发送到临时交换机。预装消息的时间不计入消费吞吐 |
| `BooleanSupplier` | 表示一个无参数、返回 `boolean` 的检查。这里传入的是查询本批 `DONE` 数量的 lambda |
| `TimeUnit` / `System.nanoTime()` | 前者表达和换算单位，后者用前后两次读数的差计算耗时 |

收到消息、业务提交、ACK 是三个不同的时点。计时结束条件是本批不同事件全部 `DONE`。测试随后再检查剩余消息、预约和通知事件数量。
