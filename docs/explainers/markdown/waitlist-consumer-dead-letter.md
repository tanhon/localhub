---
template: doc
lang: zh
title: 候补消费失败：先把死信去向接好
subtitle: 保留现有主队列，使用 RabbitMQ 4.4 的延迟重投
file: waitlist-consumer-dead-letter
---

候补主队列已有重试和死信路由，死信归档与查询也已实现。A–F 保留接入和验证过程，G–H 说明现有归档行为。仓库默认关闭候补消费开关。

## A E1 已送到，数据库却暂时失败了

假设 E1 提示场次 100 可能有名额。RabbitMQ 已接收消息，但消费者更新 MySQL 时遇到锁冲突。这次事务回滚，消费者应让 RabbitMQ 过一段时间再投递 E1。

```flow
候补主队列 -> 监听器: 投递 E1
监听器 -> 确认 ACK: MySQL 提交成功
监听器 -> 候补主队列: 暂时失败，请求延迟重投
候补主队列 -> 死信交换机: 超出失败投递上限
监听器 -> 拒绝且不重入: 消息格式无效
拒绝且不重入 -> 死信交换机: RabbitMQ 转发
死信交换机 -> 死信队列: 留待排查
```

这里的失败发生在**消费**阶段。Outbox 的 `publish_status` 仍可能是 `CONFIRMED`。发布异常列表和人工重发处理的是发送阶段，不会显示或处理这条死信。

## B Java 里只声明失败消息的目的地

打开 [RabbitMqTopologyConfiguration.java](D:/Springboot/localhub/src/main/java/com/localhub/messaging/config/RabbitMqTopologyConfiguration.java:17)。在类里追加三个常量和一个 `@Bean`。原来的主交换机、主队列和绑定不改。

```java title="追加到 RabbitMqTopologyConfiguration"
public static final String DEAD_LETTER_EXCHANGE = "localhub.deadletters";
public static final String ALLOCATION_DEAD_LETTER_QUEUE = "localhub.waitlist.allocate.dlq";
public static final String ALLOCATION_DEAD_LETTER_ROUTING_KEY = "waitlist.allocate.failed";

/** 声明候补消费失败消息的交换机、队列和绑定 */
@Bean
public Declarables waitlistAllocationDeadLetterTopology() {
    DirectExchange exchange = new DirectExchange(
            DEAD_LETTER_EXCHANGE,
            true,
            false
    );
    Queue queue = QueueBuilder.durable(ALLOCATION_DEAD_LETTER_QUEUE)
            .quorum()
            .build();
    Binding binding = BindingBuilder.bind(queue)
            .to(exchange)
            .with(ALLOCATION_DEAD_LETTER_ROUTING_KEY);
    return new Declarables(exchange, queue, binding);
}
```

死信交换机只按路由键转发。真正保存消息的是死信队列。本轮不加死信消费者，也不把死信自动送回主队列。

## C 在 RabbitMQ 给现有主队列配置策略

本机 RabbitMQ 是 4.4.0，主队列已经是 quorum。检查时，主队列没有普通策略或运维策略。用策略配置失败去向和重投规则，无需删掉再建主队列。[RabbitMQ：死信交换机与策略](https://www.rabbitmq.com/docs/dlx#configuring-a-dead-letter-exchange-using-a-policy)

等代码声明出的死信交换机、队列和绑定都可见后，在管理界面打开 **Admin → Policies → Add / update a policy**：

| 项 | 值 |
|---|---|
| Virtual host | `/` |
| Name | `localhub-waitlist-allocation-recovery` |
| Pattern | `^localhub[.]waitlist[.]allocate([.][1-9][0-9]*)?$` |
| Apply to | `Quorum queues` |
| Priority | `0` |

这个表达式匹配无后缀的主队列和 `.1`、`.2` 等主分片，排除 `.dlq` 死信队列。在 `Definition` 逐项填写下表。数字项选择数字类型。

| 键 | 值 | 作用 |
|---|---|---|
| `dead-letter-exchange` | `localhub.deadletters` | 指定死信交换机 |
| `dead-letter-routing-key` | `waitlist.allocate.failed` | 路由到候补死信队列 |
| `delivery-limit` | 数字 `3` | 限制 Broker 记录的失败投递 |
| `delayed-retry-type` | `failed` | 只延迟计为失败的重投 |
| `delayed-retry-min` | 数字 `2000` | 退避基准为 2 秒 |
| `delayed-retry-max` | 数字 `10000` | 退避最长设为 10 秒 |
| `dead-letter-strategy` | `at-least-once` | 源队列等死信目标确认后再移除 |
| `overflow` | `reject-publish` | 启用上述死信转发方式所需 |

`stream_queue` 已在本机启用。至少一次死信转发可能产生重复，目标队列不可用时也可能积压。上述次数和时间是学习默认值，不是接口完成时限。`delivery-limit` 是 Broker 的计数规则，不等于 Java 方法必定只执行三次。[RabbitMQ：quorum 延迟重投与死信转发](https://www.rabbitmq.com/docs/quorum-queues)

## D 为什么先不启用监听器？

### `basicNack` 和 `basicReject` 有什么区别？

它们都是消费者发给 RabbitMQ 的否定确认命令，不是队列策略。假设主队列投递了 E1，本次投递的 `deliveryTag` 是 42。

| 调用 | 拒绝范围 | 是否请求重入队 |
|---|---|---|
| `basicReject(42, true)` | 仅第 42 次投递 | 是 |
| `basicNack(42, false, true)` | 仅第 42 次投递 | 是 |
| `basicNack(42, true, true)` | 当前通道中编号不大于 42 的未确认投递 | 是 |
| `basicReject(42, false)` | 仅第 42 次投递 | 否 |

`basicNack` 的第二个参数是 `multiple`，决定是否批量。两个命令的最后一个参数都是 `requeue`，决定是否退回投递它的队列。若不退回，已配好死信路由的消息会转去死信队列。没有配置死信交换机时，消息会被丢弃。

`deliveryTag` 是本次投递在当前通道上的编号，不是 E1 的业务 `eventId`。重投后要用新的投递编号确认。[RabbitMQ：否定确认](https://www.rabbitmq.com/docs/nack)

切换到手动确认前，主监听器使用 `AUTO`。失败时 Spring AMQP 容器可能用 `basicNack` 退回。在本机 RabbitMQ 4.4 中，这种退回不会增加失败投递计数。只加策略，还不能保证失败消息最终进入死信队列。

现在主监听器使用手动确认。业务提交后发 `basicAck`。暂时失败用 `basicReject(tag, true)` 请求重投。无效消息用 `basicReject(tag, false)`，走死信路由。主队列的重试延迟由 RabbitMQ 管理。[RabbitMQ：失败投递计数](https://www.rabbitmq.com/docs/quorum-queues#when-is-delivery-count-incremented)

## E 这一小步的验收

先确认死信交换机、队列和绑定已声明。再确认主队列显示这条策略，死信队列没有匹配到它。不向正式队列投失败样例。

监听器改好后，用隔离的主队列和死信队列实测。暂时失败可以重投，持续失败进入死信队列。无效消息不反复重试。真实取消预约继续沿用原流程。

## F 实测：从死信里能看到什么

手动确认已接通。本轮用真实 RabbitMQ 4.4 和 MySQL，验证隔离队列里的三种失败。锁冲突由测试模拟，主队列的失败投递上限设为 2。

| 测试场景 | 主队列收到时的失败计数 | `x-death.reason` | `x-death.count` |
| --- | --- | --- | --- |
| JSON 无法解析 | `[0]` | `rejected` | 1 |
| 场次 ID 和事件记录不符 | `[0]` | `rejected` | 1 |
| 模拟持续锁冲突 | `[0, 1, 2]` | `delivery_limit` | 1 |

三条消息都保留了 `messageId`。测试核对它等于发送时设置的事件 ID，即使 JSON 无法解析。`x-death.queue` 指向源主队列，不是死信队列。`count=1` 表示从该队列因该原因进入死信一次，不是只投递过一次。[RabbitMQ：死信消息头](https://www.rabbitmq.com/docs/dlx#dead-lettered-effects-on-messages)

持续锁冲突的事件在测试里已经是 `publish_status=CONFIRMED`。进入死信后，业务状态仍是 `PENDING`。`delivery_limit` 只说明耗尽投递次数，具体异常要关联应用日志。两个直接拒绝的案例都是 `rejected`，也不能靠消息头区分根因。

```powershell title="复跑隔离观察实验"
mvn '-Dtest=WaitlistAllocationListenerIT' test
```

测试输出以 `WAITLIST_DLQ` 开头。上表是 Broker 能提供的信息，下面看应用怎样补上具体原因。

## G 失败原因为什么现在能查到？

例如消息里的场次 ID 与 Outbox 记录不一致。业务校验抛出带 `SESSION_MISMATCH` 的异常。主监听器在拒绝消息前，调用 `recordCause()` 用独立事务保存原因。业务事务回滚不会撤销这条记录。

```flow
场次校验失败 -> 保存应用原因: SESSION_MISMATCH
保存应用原因 -> 进入死信队列: 拒绝且不回主队列
进入死信队列 -> 补齐同一行: rejected 和归档时间
补齐同一行 -> 确认死信: 写入提交后才 ACK
补齐同一行 -> 管理员查询: 返回两种原因
```

死信监听器调用 `archive()`，从 `x-death` 读取来源主队列。两个监听器都用来源主队列、消息 ID 和原始正文计算 SHA-256 摘要。摘要转成 64 个十六进制字符，存为失败记录主键 `failure_key`。

同一条消息再次投递时，三项输入相同，摘要也相同。即使消息 ID 一样，正文不同也会得到不同的摘要（不考虑极罕见的哈希碰撞）。因此，重复投递不会新增记录，正文也不必入库。这里原先说的“指纹”就是这个摘要，不是 RabbitMQ 提供的另一个 ID。

### 两条 SQL 怎样写同一行？

`INSERT ... ON DUPLICATE KEY UPDATE` 先尝试插入。若 `failure_key` 已存在，MySQL 改为更新那一行。[MySQL：主键冲突更新](https://dev.mysql.com/doc/refman/8.4/en/insert-on-duplicate.html)

| 写入方法 | 主键不存在 | 主键已存在 |
|---|---|---|
| 主监听器：`saveCause()` | 写应用失败分类和 Java 异常类型，不设归档时间 | `IF` 检查归档时间。归档前更新为最近一次成功写入的原因；归档后保留旧值 |
| 死信监听器：`archive()` | 从 `x-death.reason` 记录 RabbitMQ 转入死信的原因，并写归档时间 | `COALESCE` 保留已有原因和时间，只在原字段是 `NULL` 时补写。它不更新应用侧字段 |

两条 SQL 都可补写原本为空的 `event_id`。旧死信缺少应用原因时，数据库保留 `NULL`，查询才显示 `UNKNOWN`。如果是归档写入失败，异常会写应用日志，不会写成 `brokerReason`。

### 原因不同，去重键会变吗？

两类原因都不参与计算。假设同一条消息先遇到数据库锁冲突，重试时发现事件记录不存在。第一次写 `DATABASE_LOCK`，第二次仍命中同一行，归档前可更新为 `EVENT_NOT_FOUND`。RabbitMQ 随后记录 `rejected`，两种原因会出现在同一行的不同字段中。

如果发布方重复发送，或 RabbitMQ 至少一次死信转发产生重复，只要三项输入相同，仍定位同一行。重复归档不会刷新首次归档时间。若另一份副本带来了不同的 Broker 原因，当前实现仍保留第一次归档的原因。这张表保存每条消息的归档摘要，不保存逐次失败历史。[RabbitMQ：quorum 死信转发](https://www.rabbitmq.com/docs/quorum-queues#dead-lettering)

两个监听器和查询 Controller 都依赖 `WaitlistAllocationFailureService` 接口。实现类负责计算摘要、管理事务和调用 Mapper。

| 失败场景 | `brokerReason` | `failureCode` |
|---|---|---|
| JSON 无法解析 | `rejected` | `INVALID_JSON` |
| 场次 ID 与事件不符 | `rejected` | `SESSION_MISMATCH` |
| 持续锁冲突 | `delivery_limit` | `DATABASE_LOCK` |
| 旧死信，没有应用诊断 | `rejected` | `UNKNOWN` |

```http title="使用管理员 JWT 查询"
GET /api/admin/waitlist-failures?pageNum=1&pageSize=20
```

可用 `eventId` 筛选。只有完成死信归档的记录才进入列表，短暂失败后重试成功的消息不显示。本接口只查询，不重放。

## H 死信归档失败时，为什么先等再 NACK？

例如归档线程收到一条死信，但 MySQL 暂时连不上。这次写入没有提交，线程也不能确认归档成功。

```flow
收到一条死信 -> {归档是否提交？}: 调用 archive()
{归档是否提交？} -> ACK 本次投递: 已提交
{归档是否提交？} -> 暂停当前归档线程: 写入失败，等约一秒
暂停当前归档线程 -> 退回当前死信队列: NACK，requeue=true
退回当前死信队列 --> 收到一条死信: 后续可以重新投递
```

`TimeUnit.SECONDS.sleep(1)` 暂停的是执行监听方法的 Java 线程。等待期间，消息仍未确认。它给连续重试留出间隔，不会设置 RabbitMQ 的延迟投递时间。数据库一直不可用时，这个归档线程仍会重复尝试，死信也可能积压。

如果等待被中断，例如应用正在停止，`sleep()` 会抛出 `InterruptedException` 并清除中断标记。`Thread.currentThread().interrupt()` 把标记恢复给上层。它不会继续睡完，也不会直接退出方法。本段代码接着尝试发送 NACK。

`basicNack(tag, false, true)` 中，`tag` 是当前通道上的投递编号。`false` 表示只处理这一条，`true` 表示把消息退回刚才投递它的队列。此处回的是死信队列，不会重跑候补分配。

`delivery-limit` 是队列对单条消息允许的失败投递计数上限。它不等于消息的总投递次数。本机 RabbitMQ 4.4 的 quorum 队列对这次 NACK 不增加 `x-delivery-count`。主队列用 `basicReject(tag, true)` 重试时则会计入失败。[RabbitMQ：失败投递计数](https://www.rabbitmq.com/docs/quorum-queues#when-is-delivery-count-incremented)

| 消费者 | 什么时候发 `basicAck(tag, false)` |
|---|---|
| 候补主队列 | 业务事务提交后；重复事件确认已处理时也可以 ACK |
| 候补死信队列 | 失败记录归档提交后；原候补业务没有因此变为成功 |

两处 ACK 都告诉 RabbitMQ：这次投递已处理，可以从对应队列移除。归档已提交但 ACK 未送达时，消息可能再次投递。此时用同一个 `failure_key` 更新已有行，不会重复建档。[RabbitMQ：消费者确认](https://www.rabbitmq.com/docs/confirms#consumer-acks)
