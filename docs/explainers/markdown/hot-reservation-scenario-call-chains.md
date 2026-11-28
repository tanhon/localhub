---
title: 热点预约场景与源码调用链
template: doc
lang: zh
---

跟着场次 `5371` 读代码。假设它属于活动 `1606`，热点预约功能已开启。如果你刚读到 `RETIRING`，从 **G 节**开始。如果想从头跟一笔预约，按 **B → C → D** 读。每个例子的初始条件都单独给出，方便你在 IDE 中从入口一路跳到实际读写的位置。

## A 阶段与类的总图

```flow
管理员与用户 -> HotReservationController
HotReservationController -> HotReservationServiceImpl: submit 与 query
HotReservationController -> HotReservationLifecycleImpl: 增删热点与暂停恢复
HotReservationWarmupJob -> HotReservationLifecycleImpl: warmup 与 tick
HotReservationServiceImpl -> HotReservationCacheImpl: 准入与发布确认
HotReservationServiceImpl -> RabbitHotCommandLog: 发布申请
HotReservationLifecycleImpl -> RabbitHotCommandLog: 接入、补发、系统命令与清理
HotReservationLifecycleImpl -> HotReservationCacheImpl: 初始化与结算
RabbitHotCommandLog -> HotReservationProcessorImpl: 接管与消费回调
HotReservationProcessorImpl -> MySQL: 订单、结果和消费进度
HotReservationCacheImpl -> Redis: 场次状态与申请索引
```

图里的 `Impl` 是 Spring 注入的实现。IDE 如果先跳到 `HotReservationService`、`HotReservationLifecycle`、`HotReservationCache`、`HotCommandLog` 或 `HotReservationProcessor` 接口，再跳到实现看方法体。`HotReservationMapper` 的控制行和结果 SQL 在 XML 里。`ActivitySessionMapper`、`ReservationOrderMapper` 和 `WaitlistEntryMapper` 负责原有的场次、订单与候补数据。[控制器](../../../src/main/java/com/localhub/hotreservation/controller/HotReservationController.java) · [热点 Mapper SQL](../../../src/main/resources/mapper/HotReservationMapper.xml)

打开活动页走 `GET /api/activities/1606`。详情返回的场次 ID `5371` 才用于下面的热点预约接口。页面显示的余量可以来自短时快照；提交后由热点入口准入，再由消费者核对 MySQL 中的条件。[详情与预约怎么衔接](../html/hotspot-warmup-walkthrough.html#panel-C)

## B 例 1：管理员把场次 5371 加入热点

**起点。** 场次已排期，活动已发布，预约还没截止，MySQL 暂无这条热点控制行。

```sequence num
管理员 -> Controller: PUT /api/admin/hot-sessions/5371
Controller -> Lifecycle: addHotspot 写入 PENDING
定时 Job -> Lifecycle: warmup 检查资格，写入 INITIALIZING
Lifecycle -> RabbitHotCommandLog: attach 调用 ensure，准备场次 Stream
Lifecycle -> Cache: initialize 传入余量、候补、代次和进度
Cache -> Redis: 初始化同槽五键
Lifecycle -> MySQL: 复核活动与场次状态，写入 READY
```

1. `HotReservationController.addHotspot()` 调 `HotReservationLifecycleImpl.addHotspot()`。后者加锁并用 `canWarm()` 检查可预热条件。首次登记为 `PENDING`。`HotReservationWarmupJob.warmup()` 通过 `hotspotSessionIds()` 取得当前名单。配置中的场次如果还没有控制行，也能直接由 Job 启动预热。[管理入口](../../../src/main/java/com/localhub/hotreservation/controller/HotReservationController.java#L42) · [登记](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L116) · [任务](../../../src/main/java/com/localhub/hotreservation/job/HotReservationWarmupJob.java#L28)
2. `Lifecycle.warmup()` 先提交 `INITIALIZING`，然后由 `attach()` 调 `RabbitHotCommandLog.ensure()`，为场次准备 Stream、生产者和单活消费者。之后加锁复查仍处于 `INITIALIZING`，读出数据库余量、候补人数、预约时间以及 `processedOffset`。[预热与锁内复查](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L192) · [日志接入](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L92)
3. `HotReservationCacheImpl.initialize()` 调初始化 Lua。它用 `processedOffset` 初始化 `balanceSnapshotOffset`，用代次拦住重复初始化。比如另一实例已在本代接收一笔预占，重复预热不会把它清零。复核通过后 MySQL 进入 `READY`；活动或场次状态已变化则走暂停分支。[Redis 初始化入口](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java#L82) · [初始化 Lua](../../../src/main/resources/lua/hot-reservation-initialize.lua)

## C 例 2：一笔预约从 202 走到正式订单

**起点。** `5371` 已 `READY`，在预约时间内，MySQL 余量 `100`，无人候补。用户提交 `RESERVE`，申请号简称 `A`。

```sequence num
用户 -> Controller: submit，携带申请号 A
Controller -> Service: 传场次、认证用户和请求体
Service -> Cache: admit，预占并保存 A
Service -> RabbitHotCommandLog: publish A，等待发布确认
RabbitHotCommandLog --> Service: 正向确认，入口可返回 202
RabbitMQ -> RabbitHotCommandLog: 投递 A 及 Stream 位置
RabbitHotCommandLog -> Processor: process A
Processor -> MySQL: 扣减、建单、写结果和消费进度
维护 Job -> Cache: settle A，把 MySQL 结果同步到 Redis
用户 -> Service: query A，返回 SUCCEEDED 和订单号
```

**入口。** 从 `HotReservationController.submit()` 跳到 `HotReservationServiceImpl.submit()`。Service 用申请号查已有结果，再读场次阶段。允许受理时，通过 `cache.admit()` 执行 Lua。Lua 给 A 登记命令、待发布和在途索引，同时将 `pendingCount` 加到 1。

`commandLog.publish()` 收到正向确认后，调用方尝试用 `markAccepted()` 移出待发布集合，HTTP 可返回 `202 ACCEPTED`。[提交入口](../../../src/main/java/com/localhub/hotreservation/controller/HotReservationController.java#L52) · [Service](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java#L36) · [准入 Lua](../../../src/main/resources/lua/hot-reservation-admit.lua)

**消费。** 从 `RabbitHotCommandLog` 的消息回调跳到 `HotReservationProcessorImpl.process()`。处理器在事务内查接管编号、日志位置和申请号，再核对代次、发送时限和业务条件。`RESERVE` 调 `reserve()`，再由 `createOrder()` 条件扣减 MySQL 余量、插入订单、登记通知 Outbox。

结果表与控制行的消费位置一起提交。消费可与 HTTP 发布确认并发推进。[消息回调](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L154) · [处理器](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L74) · [建单方法](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L268)

**结算和查询。** `tickSession()` 读取待同步结果，调用 `HotReservationCacheImpl.settle()`。Lua 把余量快照更新到 `99`、结清 A 的预占，Redis 从 `100 − 1` 变为 `99 − 0`。结算成功后维护任务批量标记 `redis_synced`。用户查询则走 `Controller.query() → Service.query()`，优先从 MySQL 读已提交的终态，所以可能先拿到订单号，Redis 稍后才结算。[结算入口](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java#L163) · [结果查询](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java#L115) · [结算 Lua](../../../src/main/resources/lua/hot-reservation-settle.lua)

## D 例 3 至 5：候补怎么进、出、转正

这三种用户命令走同一组提交、准入与发布方法。分岔点是 `process()` 的 `switch`，紧接着会尝试一次 `allocate()`。下表的三个初始条件彼此独立。[消费分派](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L159)

| 场景和起点 | 去哪个方法 | 看哪个结果 |
| --- | --- | --- |
| 例 3：场次已满，小林加入候补 | `JOIN_WAITLIST → join() → WaitlistEntryMapper.insert() → allocate()` | 插入 `WAITING`。没有余量时 `allocate()` 返回 `false`，保留候补。 |
| 例 4：小林还在等待，决定退出 | `LEAVE_WAITLIST → leave() → WaitlistEntryMapper.cancelWaiting() → allocate()` | 按用户、场次和目标记录退出。若原有空位，可以分给新的队首。 |
| 例 5：场次已满，小林在队首，另一人取消订单 | `CANCEL_RESERVATION → cancel() → cancelConfirmed() → 增加余量 → allocate() → createOrder() → markSuccess()` | 余量从 `0` 增到 `1`，再分给小林回到 `0`。取消命令的结果仍关联旧订单，小林的新订单关联在候补记录上。 |

`allocate()` 每次锁一个 `WAITING` 队首，按 `joined_at, id` 决定顺序。还有一种入口来自定时任务。`tickSession()` 发现等待者且满足触发条件，会发 `MAINTAIN`，由 `process() → maintain()` 决定转正、过期或失败。转正分支每条维护命令最多处理 8 人，同场次同一秒的维护消息用同一个申请号供消费端查重。[候补业务方法](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L244) · [队首 SQL](../../../src/main/java/com/localhub/waitlist/mapper/WaitlistEntryMapper.java#L309) · [维护分支](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L214) · [生成维护消息](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L413)

## E 例 6 至 9：发送不确定、业务拒绝、事务失败和接管

| 场景 | 从哪里开始追 |
| --- | --- |
| 例 6：A 预占成功，RabbitMQ 确认超时 | `publish()` 返回 `false` → `submit()` 返回 `UNKNOWN` → `tickSession()` 用 `cache.pending()` 读取原命令补发。申请号、登记时间和截止时间沿用。若两份都进了日志，第二份由 `process()` 查已有结果，只推进位置。 |
| 例 7：消费时已无名额 | `process() → reserve() → createOrder()` 的条件扣减更新零行 → `reject()` → 回滚到保存点 → 写 `FAILED` 与消费位置。后续 `settle()` 释放 A 在 Redis 的预占。 |
| 例 8：写库遇到临时异常 | `process()` 的事务异常退出 → RabbitMQ 消费回调等一秒重试当前消息。未提交的结果和进度一起回滚，后续位置等待。 |
| 例 9：消费者 A 退出，B 接管 | `consumerUpdateListener → processor.claim()` 增加 `consumerFence` → 从 MySQL `processedOffset + 1` 继续读。旧回调即使继续执行，事务内核对编号时也会被拦住。 |

[发布等待与失败返回](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L196) · [补发](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L378) · [业务失败与结果](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L175) · [接管回调](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L119) · [测试里的故障场景](../../../src/test/java/com/localhub/hotreservation/HotReservationIT.java#L233)

## F 例 10 至 11：暂停和 Redis 丢失后重建

**例 10。** 管理员暂停 `READY` 的 `5371`。入口是 `Controller.pause() → Lifecycle.pause() → beginPause(false) → startDrain()`。先写 Redis `PAUSED` 关闭新申请，再在 MySQL 记 `DRAINING`、`barrierId` 和 `barrierAfter`。[暂停入口](../../../src/main/java/com/localhub/hotreservation/controller/HotReservationController.java#L83) · [开始排空](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L255)

```sequence num
管理员 -> Lifecycle: pause，登记本轮屏障
维护 Job -> Lifecycle: tickSession 补发、结算并检查时间
Lifecycle -> RabbitHotCommandLog: 到达发送门槛，发布 BARRIER
RabbitHotCommandLog -> Processor: 按序消费到屏障
Processor -> MySQL: 核对 ID 和块时间，提交 PAUSED 与 offset
管理员 -> Lifecycle: resume，增加代次并重新预热
```

到达 `barrierAfter` 只是具备发送条件。`tickSession()` 发消息，消费者在 `process()` 里匹配 ID 和消息块时间，按当前排空类型改状态。用户或管理员查状态时，以 MySQL 已提交的阶段为准。[发送条件](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L399) · [消费屏障](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L93)

**例 11。** Redis 丢了场次键。`tickSession()` 在 `READY` 时发现 `cache.healthy()` 返回 `false`，走 `beginPause(true)`，进入 `RECOVERY_DRAINING`。恢复屏障提交后变成 `RECOVERED`。

后续维护调 `resume()`，`nextGeneration()` 增加代次，再调用 `warmup()` 用 MySQL 已提交的余量重建。这样恢复的是排空以后的实际状态。[健康检查](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java#L73) · [恢复和维护分支](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L288) · [Redis 丢失测试](../../../src/test/java/com/localhub/hotreservation/HotReservationIT.java#L281)

## G 例 12 至 13：移出热点和七天后清理

**例 12。** 管理员移除 `READY` 场次。`Controller.removeHotspot() → Lifecycle.removeHotspot() → startDrain(REMOVAL_DRAINING)`。维护发送屏障，`Processor.process()` 读到有效屏障后提交 `DISABLING`。下一轮 `tickSession()` 清 Redis 并写 `DISABLED`。

若场次起初是 `PENDING`，则直接设 `DISABLED`。符合条件时可重新登记，增加代次后回到 `PENDING`。[移除方法](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L150) · [重新登记](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L116)

**例 13。** `5371` 已 `PAUSED` 或 `DISABLED`，并超过场次结束时间加七天。`tickSession()` 先把控制行写成 `RETIRING`。后续一轮执行 `RabbitHotCommandLog.delete() → HotReservationCacheImpl.remove() → mapper.updatePhase(RETIRED)`。清理中断时，控制行仍为 `RETIRING`，维护 SQL 会继续选中它。[清理分支](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L327) · [结束时间判断](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L449) · [维护名单 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml#L65)

```flow
tickSession 读到状态 -> {是 RETIRING？}
{是 RETIRING？} -> 删除 Stream 和 Redis -> 写 RETIRED: 是
{是 RETIRING？} -> attach: 继续其他运行分支
attach -> {可以挂接？}
{可以挂接？} -> ensure 后继续维护: 是
{可以挂接？} -> return: 否
```

把 `RETIRING` 清理分支移到 `attach()` 之后，场次就会在 `if (!attach(id)) return;` 结束，下一轮仍会卡在同一个地方。读源码时可以用这个例子留意：`return` 之后的分支对哪些状态根本不可达？[attach 的拒绝条件](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L465) · [状态图与字段说明](../html/hot-reservation-database-tables.html#panel-A)
