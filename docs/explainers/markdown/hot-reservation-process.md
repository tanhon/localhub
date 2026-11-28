---
title: process 怎样把热点申请变成数据库结果
template: doc
lang: zh
---

场次 `5371` 还有 100 个名额。小林的 `RESERVE` 已经过 Redis 预占，进入 RabbitMQ Stream。假设消息位于 `43`，命令属于第 `1` 代，当前消费者的接管编号是 `8`。`process()` 负责处理这一条消息。成功时，它把数据库余量扣到 `99`，写入订单、通知事件、申请结果和消费位置。这些变化在同一个事务里提交。

## A 消息怎样进到 process

```sequence num
RabbitMQ -> RabbitHotCommandLog: 投递场次 5371 的命令
RabbitHotCommandLog -> process: 命令、日志位置、消息块时间、接管编号
process -> MySQL: 校验、处理业务、写结果和位置
MySQL --> process: 提交事务
process --> RabbitHotCommandLog: 方法正常返回
维护任务 -> Redis: 读取 MySQL 结果并结算预占
```

`RabbitHotCommandLog` 从消息体解析 `HotCommand`，校对场次 ID 后调用处理器。`c` 带申请号、用户、操作类型、目标 ID、代次及时间。[日志回调](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L131) · [命令字段](../../../src/main/java/com/localhub/hotreservation/domain/HotCommand.java)

`offset` 来自 `context.offset()`，是这条消息在日志中的位置。`storedAt` 来自 `context.timestamp()`，是消息所在块的时间。`fence` 来自消费者接管时领到的编号。

## B 事务先锁住需要判断的记录

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=70-85
```

`tx` 是构造器配置好的 `TransactionTemplate`，隔离级别是 `READ_COMMITTED`。`executeWithoutResult()` 执行回调并负责事务收尾。正常返回时可提交，未捕获的运行异常会让这次事务回滚。这里的 `status` 是 Spring 事务对象，后面会用它操作保存点。[构造器配置](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L38) · [Spring 编程式事务](https://docs.spring.io/spring-framework/reference/data-access/transaction/programmatic.html)

1. `selectActivityIdBySessionId()` 找到场次所属活动，明确接下来要锁哪一行。找不到场次就抛出异常。
2. `selectByIdForShare()` 对活动加共享锁，防止处理期间管理员改动这个活动。`selectBySessionIdForUpdate()` 锁场次，保护余量和候补操作。`selectStateForUpdate()` 最后锁热点控制行，保护编号、阶段和进度判断。
3. 控制行缺失或 `consumerFence` 不等于传入的 `fence`，抛出 `HotConsumerFencedException`。例如接管编号已变成 `9`，持有 `8` 的旧回调就会被拦住。`claim()` 在另一事务里先递增编号再读控制行，供接管回调保存。[接管方法](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L61) · [控制行加锁 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml#L51)

如果 `offset <= processedOffset`，这条日志位置已经处理过，直接结束。例如上次已提交 `43`，重新投递 `43` 时就从这里退出。

## C 屏障和重复申请会提前结束

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=87-110
```

`BARRIER` 是排空时放入 Stream 的控制命令。只有申请号等于当前 `barrierId`，并且消息块时间达到 `barrierAfter`，才会更新阶段。正常排空变 `PAUSED`，故障恢复排空变 `RECOVERED`，移除热点的排空变 `DISABLING`。无论屏障是否匹配，这条消息的位置都会被记下来，然后结束。本分支通过编号和位置检查后就进入，跳过下面用户命令的业务校验和结果插入。[屏障发送与阶段维护](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java)

普通消息还会用 `selectResult(sessionId, requestId)` 查重。这里处理的是同一笔申请出现在**不同日志位置**的情况。假设位置 `43` 已经为小林建单，补发又把同一申请写到位置 `48`。已有结果会让这次只推进消费位置到 `48`，订单和余量沿用原结果。[申请结果查询 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml#L108)

## D 执行业务前，怎样判断命令仍然有效

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=112-140
```

代码先将拟写结果设为 `SUCCEEDED`，创建保存点，然后检查命令代次和当前阶段。`READY` 和三种排空阶段允许处理同代的在途申请。排空时入口已限制新增，但此前进入日志的申请还要处理。代次不匹配或阶段无效时，`reject()` 抛出带业务原因的 `BusinessException(CONFLICT)`。

`MAINTAIN` 交给内部维护方法。用户命令先检查 `userId > 0`，并比较 Redis 登记时间与 RabbitMQ 消息块时间。`admittedAt > storedAt + 250` 会被拒绝，允许的 250 毫秒是代码给块时间或节点时钟差留的容差。若 `storedAt > publishBefore`，说明入日志超出发送窗口。维护任务补发时沿用原登记时间和发送期限。[发送期限的生成](../../../src/main/resources/lua/hot-reservation-admit.lua#L19)

接下来用 `Instant.ofEpochMilli()` 和应用时区还原登记时间 `submitted`。活动现在必须是 `PUBLISHED`，场次必须是 `SCHEDULED`。登记时间必须落在 `[bookingStartTime, bookingEndTime)`，处理时的 `now` 则必须早于场次开始。小林在预约截止前登记、稍后才被消费时，就按这两组时间分别判断。

## E 具体操作和辅助方法怎样协作

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=181-210
```

**预约 `RESERVE`。** `reserve()` 查是否有 `WAITING` 候补，以及小林在该场次是否已有 `CONFIRMED` 订单。都通过后调用 `createOrder()`。这个方法既能为直接预约建单，也能为候补转正建单。

`decrementRemainingCapacityForHotCommand()` 执行带 `remaining_capacity > 0` 条件的扣减，更新一行才继续。随后插入订单并返回订单 ID。如果订单插入失败，异常会让扣减随事务一起回滚。[条件扣减 SQL](../../../src/main/java/com/localhub/activitysession/mapper/ActivitySessionMapper.java#L206)

`createOrder()` 还用 `waitlist` 参数决定写哪种 Outbox 事件。直接预约写预约确认，候补转正写候补成功，并附上候补和订单 ID。这里将待处理通知事件写进 MySQL。后续通知流程可在事务提交后消费这些事件。[Outbox 事件写入](../../../src/main/java/com/localhub/outbox/service/impl/OutboxEventServiceImpl.java#L35)

| 分支 | 辅助方法和实际结果 |
| --- | --- |
| `JOIN_WAITLIST` | `join()` 查有效订单和已有等待记录，插入状态为 `WAITING` 的候补。返回新候补 ID。 |
| `CANCEL_RESERVATION` | `cancel()` 调用 `cancelConfirmed()`，按目标订单、用户、场次和有效状态取消订单。更新成功后，场次余量加一，返回原订单 ID。 |
| `LEAVE_WAITLIST` | `leave()` 调用 `cancelWaiting()`，按用户、场次和目标候补操作仍在等待的记录。返回原候补 ID。 |

[加入、取消、退出的代码](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L212)

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=242-267
```

四种用户命令成功执行后，都会尝试调用一次 `allocate()`。它检查场次还没开始、余量大于零，然后用 `selectFirstWaitingForUpdate()` 按 `joined_at, id` 找到并锁住队首。给队首建单成功后，用 `markSuccess()` 把候补改为 `SUCCESS` 并关联订单。例如满员时有人取消，释放的一个名额可以立刻在同一事务内给队首，最终余量仍为零。[锁定候补队首和更新 SQL](../../../src/main/java/com/localhub/waitlist/mapper/WaitlistEntryMapper.java#L309)

`maintain()` 处理内部命令。活动或场次取消时，把仍等待的记录标为失败。场次已开始时，把等待记录标为过期。活动与场次可用且预约已开始时，循环调用 `allocate()`，**当前每条维护命令最多转正 8 人**。一旦这次 `allocate()` 返回 `false`，循环立即结束。[维护分支和批量常量](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L25)

## F 保存点让业务失败也能留下一条结果

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=141-178
```

保存点可以理解为同一个事务里的撤销位置。处理器捕获错误码小于 `500` 的 `BusinessException` 时，用 `rollbackToSavepoint()` 撤回保存点之后的业务修改，把拟写结果改成 `FAILED`，保留失败原因并清掉 `businessId`。`releaseSavepoint()` 在 `finally` 释放保存点。事务还能继续执行后面的结果和进度写入。[Spring 保存点 API](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/SavepointManager.html)

错误码大于等于 `500` 的业务异常，以及未捕获的运行异常，会让事务整体回滚。比如数据库连接异常，处理器不会提交失败结果或推进位置。异常回到 `RabbitHotCommandLog` 后，只要消费者仍有资格，回调就等待一秒并重试这条消息。收到消费者被接管的异常则退出。[重试分支](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L156)

## G MySQL 提交后，谁负责给用户和 Redis 结果

完成业务操作或回滚到保存点后，`selectRemainingCapacity()` 和 `countWaitingBySessionId()` 重新读取结果。`insertResult()` 写 `HotResult`，包含申请号、代次、位置、结果、业务 ID、余量和候补人数。`updateProcessedOffset()` 把场次的进度推进到本条消息位置。小林成功时，订单、事件、结果和位置 `43` 一起提交；业务拒绝时，提交的是 `FAILED` 结果和位置 `43`。[结果写入 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml#L114) · [更新消费位置 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml#L91)

用户查询时，`HotReservationServiceImpl.query()` 优先查 MySQL 结果并校验所有者。维护任务另外查待同步行，调用 Redis 结算脚本。脚本比较代次和结果位置，再按在途申请释放预占。小林成功后的 Redis 状态从 `100 - 1` 变成 `99 - 0`。后续消费者则从已提交位置加一接着读。[查询结果](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java#L115) · [待同步结果](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L332) · [结算 Lua](../../../src/main/resources/lua/hot-reservation-settle.lua)
