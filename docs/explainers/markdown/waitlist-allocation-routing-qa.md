---
template: doc
lang: zh
title: 候补分流答疑：路由、消费并发和耗时
subtitle: 用场次 100 的一条消息串起四条评论和死信问题
file: waitlist-allocation-routing-qa
---

本文比较的是历史实验：三条主队列，每条一个或两个消费者。当前仓库默认一条主队列、一个主消费者。下文的耗时只代表当时的测试条件。

## A 逐个读 WaitlistAllocationRouting

这是项目自己的 Java `record`。它只保存 `partitionCount`，也就是主队列数量。Java 自动提供 `partitionCount()`。紧凑构造器在创建对象时拒绝小于 1 的配置。

```java src=src/main/java/com/localhub/messaging/config/WaitlistAllocationRouting.java lines=6-36
```

| 方法 | 输入和输出 | 为什么分开写 |
| --- | --- | --- |
| `routingKeyForSession(100)` | `floorMod(100, 3) = 1`，再调用 `routingKey(1)` | 发布器只知道场次 ID，不需要知道怎么算分片 |
| `routingKey(1)` | `waitlist.allocate.1` | 发布器发送和配置类声明绑定时，用同一套路由键 |
| `queueName(1)` | `localhub.waitlist.allocate.1` | 声明和订阅都需要队列名。队列名与路由键是两个值 |
| `queueNames()` | 返回第 0、1、2 条队列名组成的数组 | Spring 一次得到所有订阅目标 |
| `suffix(base, partition)` | 第 0 条保留原名；其他分片加 `.1`、`.2` | 兼容旧队列及旧路由键，避免两种名字各写一遍规则 |

`IntStream.range(0, 3)` 生成 `0、1、2`，不包含 `3`。`this::queueName` 是 `i -> this.queueName(i)` 的简写。`String[]::new` 用来创建结果数组。三步连起来就是一个普通循环。

分片数不变时，场次 `100` 和 `103` 都去 `.1`，场次 `101` 去 `.2`。配置变化会重新映射，所以切换分片数前应停发并排空旧队列。

## B 同一条队列加一个消费者能快多少

场次 `97、100、103` 的余数都是 `1`，所以都进入 `.1`。它们各有自己的场次锁。两个消费者可以同时推进两个场次。同一场次的两条消息仍要争同一把锁。

测试用真实 MySQL 和 RabbitMQ。每轮预装 30 个不同场次的事件，全部进入隔离的 `.1`，再额外重复投递一条。两种配置各预热一次，各测三轮。只变更每队列消费者数，保留三条分片和 `prefetch=1`。

```chart bar horizontal unit=事件/秒
每队列 1 个消费者 | 41.9
每队列 2 个消费者 | 66.2
```

| 每队列消费者 | 批次耗时（ms） | 中位耗时（ms） |
| --- | --- | --- |
| 1 | 920、650、715 | 715.9 |
| 2 | 502、417、452 | 452.9 |

计时从启动监听器到观察到 30 条事件均已提交。预热验证两个消费者能同时收到同一队列的消息。每轮核对订单、剩余名额和通知事件。三条队列各两个消费者时，单实例共有六个主消费者。

## C 怎样降低从取消到转正的时间

分段测试从真实取消预约接口开始。监听器提前启动，旧候补轮询关闭。测试调度器按固定延迟触发原来的发布 Job。各间隔先在不同周期位置发送请求，共测五次。发布查询只允许命中本轮测试事件。

```flow LR
取消事务提交 -> 扫描开始: 等下一次扫描
扫描开始 -> 调用发送: 查找并领取
调用发送 -> 监听器收到: RabbitMQ 路由和投递
监听器收到 -> 转正事务提交: 校验、扣名额、创建订单
```

两个事务时间点由 `afterCommit()` 记录。用 `System.nanoTime()` 做差。发送取调用时刻，不等发布确认回写。测试终点是转正提交，不包括站内通知生成。

| 扫描间隔 | 等扫描 | 扫描到发送 | 发送到收到 | 收到到提交 | 全程 |
| --- | --- | --- | --- | --- | --- |
| 5000 ms | 2469.7 ms | 12.2 ms | 12.0 ms | 24.2 ms | 2510.0 ms |
| 500 ms | 231.9 ms | 10.9 ms | 9.1 ms | 18.3 ms | 270.1 ms |

表中每列是五次的中位数。各列中位数来自不同样本，不能相加得到全程。请求安排在周期的 `10%、30%、50%、70%、90%` 处发出。

| 扫描间隔 | 五次全程耗时（ms，按发起位置排列） |
| --- | --- |
| 5000 ms | 4551.3、3539.9、2510.0、1529.1、531.3 |
| 500 ms | 465.7、367.0、270.1、171.8、71.1 |

当前发布间隔在 `application.yml` 中设为 500 ms，发布 Job 默认关闭；不再使用 `local-mq`。历史实验测得约 270 ms 的中位耗时，缩短间隔也会让空闲时更频繁地查库。持续积压时再测领取上限与发送确认。

```powershell title="复跑两个新增测试"
mvn '-Dtest=ReservationCapacityEventIT#compareOneAndTwoConsumersOnTheSameShard+measureCancellationToAllocationWithTwoPublicationIntervals' test
```

## E 订阅和调用是 Spring 自动管理的吗

是。监听器开关启用后，Spring 识别 `@RabbitListener`，求值 `#{...}`，得到队列名数组。随后，Direct 容器按配置启动订阅。RabbitMQ 客户端收到投递，Spring 调用 `onMessage()`。[Spring AMQP：启用监听端点](https://docs.spring.io/spring-amqp/reference/amqp/receiving-messages/async-annotation-driven/enable.html)

`#{...}` 执行 Spring 表达式。`@waitlistAllocationRouting` 指定 Bean 名。与它不同，`${...}` 读取配置属性。队列名在注册监听端点时求值，不是每收到一条消息就重算。

Spring 管消费者的生命周期。消息怎么校验、转正是否成功、什么时候 ACK，由项目代码决定。测试关闭了自动启动，才会手动调用 `container.start()`。

## F 死信队列能不能也加多个消费者

可以。死信队列也能挂普通消费者。三条主队列现在通过同一个死信路由键汇入一条 `.dlq`。项目只声明了死信去向，还没有自动处理死信的监听器。[RabbitMQ：死信交换机](https://www.rabbitmq.com/docs/dlx)

如果只做告警和归档，可以先给一条死信队列配一个消费者。记录或告警能幂等，且确实有积压时，再增加消费者。不需要跟主队列一样先分三条。

如果要自动重放，先区分格式错误和可恢复故障。格式错误不能原样反复重投。允许重放的事件应保留原事件 ID，限制次数，并在恢复后再投递。Outbox 的发布 `DEAD` 代表发布流程失败，与消费者拒绝后进入 `.dlq` 不是同一个状态。
