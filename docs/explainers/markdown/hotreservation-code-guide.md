---
title: HotReservation 源码导读
template: doc
lang: zh
---

先跟一个人走。小林要预约场次 `5371`，场次还有 100 个名额。开场前，系统先准备 Redis 状态和 RabbitMQ 日志。小林点击预约后，Redis 临时留住一个名额，RabbitMQ 保存申请，消费者再到 MySQL 正式建单。最后小林用原申请号查订单。下面按这个顺序读完包内 20 个 Java 文件，再看它直接用到的脚本和测试。

## A 先看五个入口各往哪里走

```flow
管理员或定时任务 -> Lifecycle: 准备场次
用户提交 -> Controller -> Service: 受理申请
Service -> Redis Lua: 预占并登记申请
Service -> RabbitHotCommandLog: 发布命令
RabbitHotCommandLog -> Processor -> MySQL: 提交订单和申请结果
Lifecycle -> Redis Lua: 同步结果并结算预占
用户查结果 -> Controller -> Service -> MySQL: 按申请号查询
```

| 文件 | 先认识它负责的动作 |
| --- | --- |
| `HotReservationLifecycle` | 定义查名单、增删热点、预热、暂停、恢复和维护的入口。 |
| `HotReservationService` | 定义用户提交申请 `submit()` 和查询结果 `query()`。 |
| `HotReservationCache` | 定义 Redis 操作，包括初始化、准入、确认、补发读取和结算。 |
| `HotCommandLog` | 定义场次日志的 `ensure()`、`publish()` 和 `delete()`。 |
| `HotReservationProcessor` | 定义消费者接管 `claim()` 和处理一条消息 `process()`。 |

这些接口告诉调用者可执行哪些动作。方法具体怎样做，要看下面对应的 `Impl`，日志接口的实现叫 `RabbitHotCommandLog`。[Service 接口目录](../../../src/main/java/com/localhub/hotreservation/service) · [日志接口](../../../src/main/java/com/localhub/hotreservation/messaging/HotCommandLog.java)

## B 系统先把场次准备到 READY

**`HotReservationProperties.java`** 绑定 `localhub.hot-reservation`。`enabled` 是总开关，`sessionIds` 给旧配置保留初始名单。`publishWindowMs` 是命令从登记到持久入日志的时间窗口。`confirmTimeoutMs` 用于等待 RabbitMQ 确认。`maxPending` 用于在途限制和生产者配置。

`streamHost`、`streamPort`、`streamNodes` 提供连接地址，`streamPrefix` 决定日志名，`replicas` 用于请求初始 Stream 成员数。[配置类](../../../src/main/java/com/localhub/hotreservation/config/HotReservationProperties.java) · [默认值](../../../src/main/resources/application.yml#L45)

**`HotReservationWarmupJob.java`** 在功能启用时注册。`warmup()` 用 `lifecycle.hotspotSessionIds()` 取名单，逐个预热，一项报错会记日志并继续。当前名单由数据库记录和未曾登记的初始配置合成。`maintain()` 则调用 `tick()` 做补发、结算和状态推进。

两个任务各自按配置调度。[Job](../../../src/main/java/com/localhub/hotreservation/job/HotReservationWarmupJob.java) · [名单合并](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L80)

**`HotReservationLifecycleImpl.java` 的预热部分。** `addHotspot()` 用 `lock()` 依次锁活动和场次，检查 `canWarm()`。它要求活动已发布、场次已排期且预约未截止。首次登记为 `PENDING`；已经停用的场次重新加入时，推进 `generation` 再设为 `PENDING`。

`warmup()` 把待准备场次推进到 `INITIALIZING`，然后 `attach()` 建立日志接入。接下来重新加锁，读出数据库余量、候补人数和时间，交给 `cache.initialize()`。达到条件后记为 `READY`，活动或场次状态变化则暂停。`millis()` 按应用时区把业务时间转成毫秒，供 Redis 按时间戳比较。[登记](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L93) · [预热](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L152)

**`hot-reservation-initialize.lua`** 接收该场次五个同槽键和初始数据，旧代次或相同代次直接跳过。新代次会重建 `state`、`requests`、`users`、`publish-pending`、`inflight`。这些键依次保存准入状态、申请和标记、用户在途索引、待确认发布和待结算记录。初始化后的例子是 `dbRemaining=100`、`pendingCount=0`。两台应用重复预热同一代时，后来的初始化无法把已经发生的预占清零。[初始化 Lua](../../../src/main/resources/lua/hot-reservation-initialize.lua) · [键定义](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java#L36)

## C 点击预约之后，怎样从请求变成日志命令

**`HotReservationController.java`** 提供用户提交和查询，以及管理员查名单、增删热点、暂停、恢复和查状态。提交接口从已认证身份取得用户 ID，把路径上的场次 ID 和请求体传给 Service。`ACCEPTED` 映射到 HTTP `202`，发布结果 `UNKNOWN` 映射到 `503`，已有终态可以直接返回。[Controller](../../../src/main/java/com/localhub/hotreservation/controller/HotReservationController.java#L37)

| 数据文件 | 小林这一笔经过时装了什么 |
| --- | --- |
| `HotCommandRequest.java` | 用户提交的 `requestId`、`type`、`targetId`。新预约提交 `RESERVE`，没有 `targetId`。取消或退出时用 `targetId` 指定旧订单或候补记录。 |
| `HotCommand.java` | Redis 准入后形成的内部命令。加上 `sessionId`、`userId`、`generation`、登记时间 `admittedAt` 和最晚持久入队时间 `publishBefore`，随 JSON 进入日志。`Kind` 还定义内部 `MAINTAIN` 和 `BARRIER`。 |
| `HotCommandResponse.java` | 返回申请号、当前状态、业务记录 ID 和原因。申请刚入日志时可以只有申请号和 `ACCEPTED`。 |

**`HotReservationServiceImpl.java`** 的 `submit()` 先查 MySQL 是否已有这个场次和申请号的终态，并核对用户、类型和目标记录。没有终态才查控制行。`READY` 允许新申请进入准入，排空阶段只允许已有申请重试。`cache.admit()` 返回旧命令或新命令后，Service 再校验申请号绑定的参数。

已确认发布的申请可直接返回 `ACCEPTED`，其余调用 `commandLog.publish()`。确认失败或未返回时给出 `UNKNOWN`，同一个操作继续用原申请号。[提交方法](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java#L36)

**`HotReservationCacheImpl.java`** 把 Java 调用变成 Redis 命令和脚本参数。`keys(id)` 给五个键使用相同的 `{5371}`，`script()` 从 classpath 加载 Lua 并声明返回类型。`admit()` 将脚本的拒绝结果转成业务错误，或把成功结果还原成 `HotCommand`。`command()` 和 `accepted()` 查申请登记与确认标记。`pending()` 从待发布集合取待补发命令。

`healthy()` 检查五键和 Redis 阶段。`pause()` 关闭准入，`remove()` 清理键。[Redis 接入类](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java)

**`hot-reservation-admit.lua`** 先确认键完整，再查申请号。已有命令直接复用，后面的判断只对新申请执行。新申请要满足允许新单、Redis 阶段为 `READY`、预约窗口内和在途未满等条件。

`RESERVE` 还要满足候补优先和 `dbRemaining > pendingCount`，通过后把 `pendingCount` 加一。小林预占后，MySQL 仍有 100，Redis 可继续受理 `100 − 1 = 99` 笔。脚本同时写申请和待发送、在途索引。[准入脚本](../../../src/main/resources/lua/hot-reservation-admit.lua)

**`RabbitHotCommandLog.java`** 的 `ensure()` 创建场次日志及生产、消费接入，`publish()` 把命令序列化成 JSON，等 RabbitMQ 发布确认。收到正向确认后，`markAccepted()` 调用 **`hot-reservation-accepted.lua`**。脚本检查代次和命令是否仍在，再写 `accepted` 标记并移出待发布集合。这个动作保留在途预占，直到 MySQL 结果回来才结算。`delete()` 删除退役场次的 Stream，应用关闭时的 `close()` 释放本地客户端。[发送和接管详解](../html/hotspot-warmup-walkthrough.html#panel-G) · [确认脚本](../../../src/main/resources/lua/hot-reservation-accepted.lua)

## D 消费者接过命令，什么时候真的建单

**`HotReservationProcessorImpl.java`** 的 `claim()` 在消费者成为活跃实例时领取接管编号。`RabbitHotCommandLog` 读取控制行的 `processedOffset`，从下一条消息开始读。`process()` 接收命令、日志位置、消息块时间和接管编号，开启事务并锁活动、场次和控制行。它先检查编号、位置和已有结果，再核对申请所属代次、发送时限和业务状态。[接管与处理](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L61)

| 处理器方法 | 用什么数据，最后写什么 |
| --- | --- |
| `reserve()`、`createOrder()` | 检查候补优先和重复预约，条件扣减 MySQL 名额，插入确认订单并登记通知 Outbox。返回订单 ID。 |
| `join()` | 检查用户还没有有效预约或候补，插入候补记录并返回候补 ID。 |
| `cancel()` | 校验目标订单归属与状态，取消订单并释放名额，返回原订单 ID。 |
| `leave()` | 校验候补归属与状态，退出候补，返回原候补 ID。 |
| `allocate()` | 场次开始前有余量时锁定候补队首，尝试建单并标记转正，一次调用最多转正一人。 |
| `maintain()` | 根据场次状态和时间处理候补失败、过期或后续转正。 |
| `reject()` | 抛出业务冲突，让处理器按业务拒绝路径记录失败。 |

用户命令执行后可以调用 `allocate()`，所以取消释放的名额可能在同一事务内给原候补队首。

处理器用保存点处理业务拒绝。先撤销这条命令的部分业务修改，再写 `FAILED`。成功时写 `SUCCEEDED` 和业务 ID。结果和 `processed_offset` 与业务变化一起提交。不可作为业务失败提交的异常会向外抛，日志回调在接管资格仍有效时等待一秒重试当前消息。[保存点和结果写入](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L114) · [业务操作](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L180) · [日志回调](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L111)

**`HotConsumerFencedException.java`** 是旧消费者的停止信号。例如 A 领到编号 7，B 接管后数据库变成 8，A 的旧处理事务检查到编号不匹配就抛异常。`RabbitHotCommandLog` 捕获它后结束旧回调，B 从数据库已提交的位置接着读。[异常类](../../../src/main/java/com/localhub/hotreservation/domain/HotConsumerFencedException.java)

## E 两张表和 Redis 怎样交接结果

| 文件 | 阅读时看什么 |
| --- | --- |
| `HotState.java` | `hot_session_control` 的 Java 记录。`phase` 管运行阶段，`generation` 管哪一轮，`consumerFence` 管当前消费者资格，`processedOffset` 管恢复进度。`barrierId`、`barrierAfter` 用于匹配暂停或恢复屏障。 |
| `HotResult.java` | `hot_command_result` 的 Java 记录。带申请身份、操作结果、业务 ID、日志位置、处理后的余量和候补人数。 |
| `HotReservationMapper.java` | 声明读控制行、加锁、改阶段、推进代次和位置、写结果及查未同步结果的 Java 方法。 |
| `HotReservationMapper.xml` | 提供这些方法实际执行的 SQL，并把数据库列映射为 `HotState` 或 `HotResult`。`selectStateForUpdate()` 锁控制行，`selectUnsyncedResults()` 按日志位置读待结算记录。 |
| `schema.sql` | 定义每场次一行的控制表，以及按场次和申请号唯一定位的结果表。 |

[Mapper 接口](../../../src/main/java/com/localhub/hotreservation/mapper/HotReservationMapper.java) · [对应 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml) · [两张表字段说明](../html/hot-reservation-database-tables.html)

小林的订单已经提交，MySQL 余量变为 99。维护任务从结果表读取 `redis_synced=false` 的记录，`cache.settle()` 调用 **`hot-reservation-settle.lua`**。脚本校验代次，只有更新的结果位置可覆盖 Redis 余量和候补快照。

`ZREM` 成功移除该申请的在途项时，才按命令类型释放预占。这样重复结算也不会多减一次。小林这单结算完后，Redis 变成 `99 − 0 = 99`，维护任务再标记结果已同步。[结算脚本](../../../src/main/resources/lua/hot-reservation-settle.lua) · [维护任务同步结果](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L294)

小林调用 `query()` 时，优先读 MySQL 终态并核对用户。没有终态才查 Redis。登记且确认了就返回 `ACCEPTED`，还无法确认则返回 `UNKNOWN`。读 Redis 失败时，这个查询可以返回 `RECOVERING`。因此有了 `SUCCEEDED`，用户就能查到订单号，即使 Redis 还在等结算。[查询方法](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java#L115)

## F 场次暂停、移除和恢复怎么走

**`HotReservationLifecycleImpl.java` 的后半段。** `pause()` 进入 `beginPause()`，`startDrain()` 先关闭 Redis 新申请入口，再生成屏障 ID 和最早发送时间。`tick()` 遍历维护名单，`tickSession()` 补发待确认命令、结算结果，再在条件满足时发布 `BARRIER`。消费者处理到匹配的屏障后更新阶段和位置。

正常暂停到 `PAUSED`，Redis 异常恢复到 `RECOVERED`。

`resume()` 推进代次，调用 `warmup()` 从 MySQL 当前状态重新初始化。[暂停与恢复入口](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L212) · [消费屏障](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L83)

`removeHotspot()` 按当前阶段选择直接停用或先排空。运行中的场次可经过 `REMOVAL_DRAINING`、`DISABLING` 到 `DISABLED`。`isLeaving()` 和 `isInactive()` 帮助预热与日志接入判断这些阶段。到达退役条件后，维护任务删除日志和 Redis 状态。`attach()` 与清理共用锁，并检查阶段，避免另一个实例按旧状态重新建日志。[移除入口](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L119) · [维护与清理](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L250)

包外的 `ActivitySessionMapper` 让普通预约和候补入口识别已经切换到热点模式的场次。普通候补转正与维护任务也会跳过热点场次。修改活动或场次的管理路径会检查相关热点是否已暂停。处理器仍用活动、场次、订单、候补的 Mapper 写正式业务，并通过 `OutboxEventService` 记录通知。[包外场次规则](../../../src/main/java/com/localhub/activitysession/mapper/ActivitySessionMapper.java#L20) · [处理器依赖](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L27)

## G 怎么用测试把主线走一遍

| 文件 | 适合用来回答的问题 |
| --- | --- |
| `HotReservationControllerTest.java` | 匿名用户和非管理员能否进入各自受保护的入口？ |
| `HotReservationServiceImplTest.java` | 发布超时怎么返回？确认后 Redis 标记失败怎么办？怎样复用持久结果和校验用户？ |
| `HotReservationIT.java` | 预热会不会清掉预占？取消和候补能否按顺序处理？Redis 丢失、数据库异常、Stream leader 故障和消费者接管时会怎样？ |

如果想从代码看一遍主线，可以从 `HotReservationIT.admissionAndProjection_shouldNotDoubleDeductOrResetAcrossInstances()` 开始。先跟一次申请，再回头看 Redis 丢失恢复和运行时移除。`scripts/run-hot-reservation-tests.py` 组织隔离环境执行集成测试，`scripts/hot-reservation-test/` 保存对应 RabbitMQ 测试配置。`scripts/prepare-hot-reservation-baseline.py` 为基线验证准备数据。[测试目录](../../../src/test/java/com/localhub/hotreservation) · [集成测试入口](../../../scripts/run-hot-reservation-tests.py) · [基线准备脚本](../../../scripts/prepare-hot-reservation-baseline.py)
