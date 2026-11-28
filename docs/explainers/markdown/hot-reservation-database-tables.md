---
title: 热点预约的两张 MySQL 表
template: doc
lang: zh
---

`hot_session_control` 每场次一行，保存热点流程的阶段和消费进度。`hot_command_result` 每个已处理并记结果的申请一行，保存结果与待同步 Redis 的数据。以 `5371` 为例，控制行回答「处理到哪了」，结果行回答「我的申请处理得怎样」。[建表 SQL](../../../src/main/resources/db/mysql/schema.sql)

## A hot_session_control 记录场次怎样运行

| 字段 | 实际含义 |
| --- | --- |
| `session_id` | 场次 ID，例如 `5371`。主键，同时关联 `activity_session.id`。 |
| `phase` | 热点流程当前阶段。建表默认 `INITIALIZING`。完成预热后进入 `READY`，此时入口仍会检查预约时间。 |
| `generation` | 受理状态的代次，默认 `1`。恢复或重新启用时推进，Redis 初始化和正式消费都用它区分新旧批次。 |
| `consumer_fence` | 消费者接管编号，默认 `0`。新的活跃消费者领取时递增，处理事务只接受当前编号。 |
| `processed_offset` | 最近成功记账的 Stream 位置，默认 `-1`，表示还未处理。接管时从这个值加 `1` 开始读。 |
| `barrier_id` | 当前排空屏障的 UUID，默认 `NULL`。用于认出本次暂停、恢复或移除所发的屏障命令。 |
| `barrier_after` | 允许发送该屏障的最早时间，Unix 毫秒时间戳，默认 `0`。消费者还会核对屏障的日志存储时间。 |
| `updated_at` | 控制行最后更新时间，由 MySQL 自动更新。消费进度、阶段等变化都可能更新它。 |

`generation` 回答「申请属于哪一轮」，`consumer_fence` 回答「当前谁能提交」，`processed_offset` 回答「这条日志处理到哪」。例如应用 A 处理到位置 `42` 后退出，B 接管时可以保持同一代次，领取新的消费编号，再从 `43` 开始。A 之后恢复连接，持旧编号就无法提交。[消费接管](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L97) · [事务内校验](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L67)

### 状态图一：登记、预热、暂停和故障恢复

下图跟踪 MySQL 控制行的 `phase`。以 `5371` 为例，管理员加入热点名单后，预热任务准备 Redis 与 Stream，场次才进入 `READY`。图中的「尚无控制行」表示场次还没有对应的数据库记录。

```flow
(尚无控制行) -> PENDING: 管理员加入热点
(尚无控制行) -> INITIALIZING: 初始配置场次直接预热
PENDING -> INITIALIZING: 预热任务确认符合条件
INITIALIZING -> READY: 准备完成且活动与场次有效
INITIALIZING -> PAUSED: 初始化末尾发现活动或场次状态变化
READY -> DRAINING: 手动或自动暂停
DRAINING -> PAUSED: 消费有效屏障
PAUSED -> INITIALIZING: 管理员恢复，代次加一
READY -> RECOVERY_DRAINING: 维护发现 Redis 状态不健康
RECOVERY_DRAINING -> RECOVERED: 消费有效屏障
RECOVERED -> INITIALIZING: 恢复任务或管理员恢复，代次加一
```

| 状态 | 到这个状态时，代码已经做了什么 |
| --- | --- |
| `PENDING` | 已登记到热点名单，等待 Job 预热。尚未切换普通同步预约入口。 |
| `INITIALIZING` | 已开始准备热点模式。代码挂接 RabbitMQ Stream，再按当前 MySQL 余量、候补人数和代次初始化 Redis。失败时可留在这里，由后续维护重试。 |
| `READY` | 场次已准备好。新热点申请还要通过 Redis 的 `READY`、预约时间和额度等检查。 |
| `DRAINING` | 正常暂停过程中，已关闭新申请准入，消费者继续处理本轮在途命令。 |
| `PAUSED` | 已通过正常排空屏障。初始化末尾发现活动不再发布或场次不再排期，也可以直接进入此状态。 |
| `RECOVERY_DRAINING` | 维护检测到 Redis 状态不健康后开始排空。让日志中已经受理的申请继续处理，再重建 Redis。 |
| `RECOVERED` | 恢复屏障已处理，随后可以从 MySQL 的实际状态重建。维护任务会调用 `resume()`，代次加一后进入 `INITIALIZING`。 |

`canWarm()` 要求活动已发布、场次处于 `SCHEDULED` 且预约尚未截止。它用于管理员首次登记或重新加入，也用于从无控制行或 `PENDING` 开始预热。到了 `INITIALIZING`，代码在挂接日志后重新拿锁，确认仍处在这个阶段才初始化 Redis。[登记与资格检查](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L98) · [预热过程](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L173)

正常暂停可以由管理员触发。维护任务也会在场次开始并超过发送窗口后，走自动暂停分支。`resume()` 允许从 `PAUSED` 或 `RECOVERED` 恢复，先增加 `generation`、清除旧 `barrier_id`，再重新预热。恢复时会继续使用当前日志和已提交的消费位置。[暂停和恢复](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L234) · [自动暂停](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L353) · [递增代次 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml#L104)

### 状态图二：移出热点名单、重新加入和退役

```flow
(尚无控制行) -> DISABLED: 移除尚未登记的初始配置场次
PENDING -> DISABLED: 预热前移除
INITIALIZING -> REMOVAL_DRAINING: 初始化中移除
READY -> REMOVAL_DRAINING: 运行中移除
DRAINING -> REMOVAL_DRAINING: 正常排空中改为移除
RECOVERY_DRAINING -> REMOVAL_DRAINING: 故障排空中改为移除
REMOVAL_DRAINING -> DISABLING: 消费有效屏障
PAUSED -> DISABLING: 已暂停后移除
RECOVERED -> DISABLING: 恢复排空完成后移除
DISABLING -> DISABLED: 维护清除场次 Redis 状态
DISABLED -> PENDING: 符合条件时重新加入，代次加一
PAUSED -> RETIRING: 场次结束超过七天
DISABLED -> RETIRING: 场次结束超过七天
RETIRING -> RETIRED: 维护删除 Stream 和 Redis 状态
```

| 状态 | 到这个状态时，代码已经做了什么 |
| --- | --- |
| `REMOVAL_DRAINING` | 退出热点模式前排空。若原本已在正常或故障排空中，改状态即可沿用当前屏障。 |
| `DISABLING` | 已排空，等待维护任务删除场次 Redis 状态。普通同步入口仍受热点控制行约束。 |
| `DISABLED` | 热点模式已停用，热点状态检查允许普通入口按原业务规则处理。控制行保留，防止初始配置把已移除场次自动加回。手动重新加入时会推进代次。 |
| `RETIRING` | 达到日志清理条件，等待删除 Stream 和 Redis 状态。 |
| `RETIRED` | Stream 和 Redis 状态已清理，控制行仍保留。当前加入热点接口拒绝这个阶段。 |

例如 `5371` 正在 `READY`，管理员点击「移除热点」后先进入 `REMOVAL_DRAINING`。消费者处理屏障后提交 `DISABLING`，维护清掉 Redis 后提交 `DISABLED`。移除和退役隔着一段日志保留时间。等场次结束超过七天，后续维护才会进入 `RETIRING` 并清理日志。已提交的 MySQL 申请结果会保留在结果表。[移除分支](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L132) · [维护清理](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L293) · [普通入口状态检查](../../../src/main/java/com/localhub/activitysession/mapper/ActivitySessionMapper.java#L20)

三个排空状态等待的是同一种 `BARRIER`。消费者比对当前屏障 ID 和消息块时间，再按**处理当下的 `phase`**决定转到 `PAUSED`、`RECOVERED` 还是 `DISABLING`。因此暂停过程中改为移除，原屏障仍能完成排空，之后走移除流程。[屏障消费分支](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L93)

### Stream 位置和 processed_offset

`localhub.hot.5371` 是一份按追加顺序保存的申请日志。RabbitMQ 给消息一个位置，叫 `offset`。例如预约 A 在 `42`，取消 B 在 `43`。

位置只在所属 Stream 中有意义。`5375` 的 Stream 可以有自己的 `42`。已读消息可以在日志保留期间重新读取。[RabbitMQ Stream 的存储与读取](https://www.rabbitmq.com/docs/streams#consuming)

`processed_offset` 是 LocalHub 已经**提交到 MySQL 的消费进度**。RabbitMQ 把位置 `43` 交给应用时，数据库里的值还可以是 `42`。

只有消费事务成功提交，进度才推进到 `43`。如果事务回滚，接管的消费者仍从 `42 + 1` 开始读。[消费事务](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L71) · [接管时从下一位置继续](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L117)

成功建单、业务失败终态、重复申请和屏障都可能推进这个位置。因此同样是提交到 `43`，具体的预约结果还要按申请号查结果表。

### 屏障怎样把 DRAINING 推进到 PAUSED

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=253-284
```

管理员调用 `pause(5371)` 时传给 `beginPause()` 的 `false` 表示走正常暂停，所以目标阶段是 `DRAINING`。维护发现 Redis 状态不健康时也会用这个方法，传 `true`，目标阶段是 `RECOVERY_DRAINING`。[管理接口](../../../src/main/java/com/localhub/hotreservation/controller/HotReservationController.java#L83)

`executeWithoutResult()` 让回调在 MySQL 事务里执行。`lock(id)` 按活动、场次的顺序加排他锁，接着 `selectStateForUpdate()` 锁热点控制行。这样两个管理请求不能同时基于同一个 `READY` 状态发起排空。控制行不存在时抛出 `NOT_FOUND`。状态已经离开 `READY` 时直接结束，原来的屏障 ID 和时间继续有效。[加锁方法](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L64) · [Spring 编程式事务](https://docs.spring.io/spring-framework/reference/data-access/transaction/programmatic.html)

`startDrain()` 先执行 `cache.pause(id)`，把 Redis 状态哈希的 `phase` 写成 `PAUSED`。新申请即使刚从 MySQL 读到 `READY`，在 Redis 关门后执行准入 Lua 也会被拒绝。Lua 会先查原申请号，已登记的命令仍可用于重试。Redis 的 `PAUSED` 表示关闭准入。MySQL 接着进入 `DRAINING`，表示仍在排空。[Redis 暂停](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java#L163) · [准入 Lua](../../../src/main/resources/lua/hot-reservation-admit.lua#L2)

`UUID.randomUUID().toString()` 生成本轮屏障 ID。`requestBarrier()` 用一条 SQL 把目标阶段、屏障 ID 和最早发送时间写入控制行。此时尚未发布消息。MySQL 事务负责提交控制行，Redis 写入是独立操作。若 Redis 关门成功后 MySQL 更新失败，数据库回滚不会自动撤销 Redis 的关门动作。[登记屏障 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml#L98)

假设管理员暂停 `5371`。有一笔申请已经在 Redis 登记，但仍在等 RabbitMQ 发布确认。系统要先停止受理新申请，再给此前登记的申请留出发送时间。之后，它在**同一条场次 Stream** 追加一条 `BARRIER` 控制消息。消费者按日志顺序读到有效屏障时，排在屏障前的消息已经处理完，才在 MySQL 记录 `PAUSED`。[发起排空](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L254) · [消费屏障](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L89)

| 字段 | 在暂停过程中怎么用 |
| --- | --- |
| `barrier_id` | 发起排空时生成的 UUID。维护任务用它当作 `BARRIER` 的 `requestId`。消费时比对这两个值，确认收到的是本轮屏障。 |
| `barrier_after` | 允许发送屏障的最早时间，存 Unix 毫秒。当前默认发送窗口为 5 秒，再加 1 秒，所以示例中 12:00:00 发起排空，最早 12:00:06 才进入发送条件。 |
| `processed_offset` | 消费到屏障后也记下其位置。假设屏障在位置 `44`，阶段变为 `PAUSED` 和进度推进到 `44` 会一起提交。 |

```sequence num
管理员 -> LocalHub: 暂停 5371
LocalHub -> Redis: 关闭新申请入口
LocalHub -> MySQL: DRAINING，写入屏障 ID 和最早发送时间
维护任务 -> RabbitMQ: 到达最早发送时间后，追加本轮 BARRIER
RabbitMQ -> 消费者: 按序交付预约、取消、BARRIER
消费者 -> MySQL: 核对屏障，提交 PAUSED 和 processed_offset
```

维护任务用当前时间检查能否发送。消费者再用 RabbitMQ 的**消息块时间**检查是否达到 `barrier_after`。ID 不匹配或时间过早时，这条屏障只推进位置，阶段继续保持排空。例子中的 12:00:06 是最早发送时间，实际暂停还要等维护任务发送以及消费者处理到它。[屏障发送条件](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L339) · [默认发送窗口](../../../src/main/resources/application.yml#L49)

## B hot_command_result 记录一条命令的结果

| 字段 | 实际含义 |
| --- | --- |
| `session_id` | 申请对应的场次，外键关联控制行。 |
| `request_id` | 这一次操作的 UUID。同一个操作重试沿用它，项目按场次和申请号查已有结果。 |
| `user_id` | 发起命令的用户 ID。系统维护命令使用 `0`。 |
| `command_type` | 操作类型。用户命令有 `RESERVE`、`JOIN_WAITLIST`、`CANCEL_RESERVATION`、`LEAVE_WAITLIST`，系统维护命令可写入 `MAINTAIN`。屏障直接推进状态和位置。 |
| `target_id` | 操作已有记录时传入的目标。取消预约时是订单 ID，退出候补时是候补记录 ID。新预约、加入候补时为空。 |
| `generation` | 该命令携带的场次代次，用于判断是否属于当前一轮。 |
| `stream_offset` | 这条命令在场次 Stream 里的位置。控制行的 `processed_offset` 随处理推进，此处保留该命令的位置。 |
| `status` | 持久终态 `SUCCEEDED` 或 `FAILED`。入口返回的 `ACCEPTED` 表示已确认入日志。 |
| `reason` | 业务失败原因，例如名额不足。成功时通常为空。 |
| `business_id` | 操作结果关联的业务记录。预约成功填新订单 ID，加入候补填新候补 ID。取消或退出成功时填被操作记录的 ID。失败和维护通常为空。 |
| `remaining_capacity` | 处理这条命令后查到的场次余量，用于同步 Redis 的数据库余量快照。 |
| `waiting_count` | 处理这条命令后查到的有效候补人数，用于同步 Redis 准入状态。 |
| `redis_synced` | 结果的 Redis 结算是否已处理。默认 `FALSE`，结算成功后改为 `TRUE`。已经被新代次接管的旧结果也可标为已处理。 |
| `created_at` | MySQL 写入结果行的时间，由数据库填写。用户提交时间来自命令。 |

联合主键 `(session_id, request_id)` 用来查询、复用同一申请的结果。唯一键 `(session_id, stream_offset)` 避免同一场次日志位置关联两条结果。同步索引 `(redis_synced, session_id, stream_offset)` 支持维护任务按场次查未处理结果并按日志顺序补结算。[结果查询和同步 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml#L108)

## C 一笔预约怎样把两张表连起来

假设 `5371` 的当前代次是 `1`，消费者处理位置 `42` 的预约 A。`process()` 在事务中校验消费者编号和日志进度。成功时，扣减 MySQL 余量、保存订单和结果，再把控制行的 `processed_offset` 推进到 `42`。这些变化一起提交。A 用同一申请号查询时，可以从结果行拿到 `SUCCEEDED` 和订单号。[结果与位置的同事务写入](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L67)

事务提交后，结果行开始是 `redis_synced = FALSE`。维护任务读取它，用该命令的代次、位置、余量与候补人数结算 Redis。随后标记已同步。因此 MySQL 已写好成功结果时，Redis 仍可能暂时显示这笔预占待结算。[维护代码](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L294) · [Redis 结算](../../../src/main/resources/lua/hot-reservation-settle.lua)
## D tick 和 tickSession 怎样推进场次

`HotReservationWarmupJob.maintain()` 定时调用 `tick()`。`tick()` 是一轮维护，`tickSession(id)` 是这一轮里对一个场次的处理。当前 `fixedDelay` 默认 `250ms`，从上一轮结束开始算。每轮顺序处理多个场次，连续发布、等待确认等耗时会延长两轮的实际间隔。[Job 调度](../../../src/main/java/com/localhub/hotreservation/job/HotReservationWarmupJob.java#L36) · [Spring fixedDelay](https://docs.spring.io/spring-framework/reference/integration/scheduling.html)

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=308-324
```

总开关关闭时直接返回。`selectMaintenanceSessionIds(now.minusDays(7))` 从 MySQL 选出需要维护的场次。平时跳过 `PENDING`、`DISABLED` 和 `RETIRED`；`DISABLED` 场次结束超过七天时重新纳入清理。一场失败会在循环内部记日志，后面的场次还能继续处理。[维护名单 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml#L65)

### 先判断本轮是否要走专门的状态分支

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=326-355
```

| 当前阶段或条件 | 本轮处理 |
| --- | --- |
| `DISABLING` | 加锁重读阶段，删除场次 Redis 键，再记为 `DISABLED`。 |
| 到期的 `DISABLED` | 加锁确认状态与结束时间，改为 `RETIRING`。 |
| `RETIRING` | 删除 Stream 和 Redis 状态，记为 `RETIRED`。 |
| `attach(id)` 返回 `false` | 当前阶段不再适合挂接日志，结束本轮对该场次的处理。 |
| `INITIALIZING` | 调 `warmup(id)` 继续初始化。 |
| `RECOVERED` | 调 `resume(id)`，推进代次再预热。 |
| `READY` 但 `healthy(id)` 返回 `false` | 五个 Redis 键不齐或 Redis 阶段不是 `READY`。发起故障排空，进入 `RECOVERY_DRAINING`。 |

`attach()` 加活动和场次锁，再读阶段。符合条件才调用 `commandLog.ensure(id)`，让本实例具备日志生产和消费接入。前表中的分支都提前返回，避免本轮继续按旧阶段执行后面的操作。`state` 是本轮开头读到的值；需要保护的阶段转换会在相应操作中重新加锁检查。[挂接日志](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L397) · [Redis 健康检查](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java#L64)

### 接着补发申请、结算结果，最后判断是否发屏障

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=376-406
```

第一步，`cache.pending(id)` 从 Redis 待发布集合取一批原命令。它们保留原申请号、登记时间和发送期限。`publish()` 收到正向确认后才调用 `markAccepted()`，标记已确认并移出待发布集合。一次发送没有拿到确认时，仍可以在后续维护中补发。此时不会直接释放预占，消费者会按原发送期限判断命令。[待发送命令读取](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java#L139) · [确认脚本](../../../src/main/resources/lua/hot-reservation-accepted.lua)

第二步，`selectUnsyncedResults()` 从 MySQL 按日志位置取最多 256 条待同步结果。旧代次结果直接列入已处理名单；其余交给 `cache.settle()`。Lua 核对代次，只用更靠后的结果刷新余量和候补快照，再结算对应的在途预占。

本轮处理完的申请号最后批量标记 `redis_synced = TRUE`。[待同步查询和批量标记](../../../src/main/resources/mapper/HotReservationMapper.xml#L128) · [结算脚本](../../../src/main/resources/lua/hot-reservation-settle.lua)

第三步，若本轮场次处于三个排空阶段之一，并且 `clock.millis() >= barrierAfter`，用 `barrierId` 发送 `BARRIER`。维护线程负责发消息。消费者读到有效屏障后，才在 MySQL 改阶段和记位置。这里的发送条件没有要求待发送和待结算集合都为空。屏障仍未被消费时，下一轮可能再发同一屏障 ID。[消费屏障](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L93)

### 屏障命令的八个参数

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=397-411
```

| 传入值 | 对应字段和用途 |
| --- | --- |
| `id` | `sessionId`，决定发到哪个场次的 Stream。 |
| `state.barrierId()` | `requestId`，复用发起排空时保存的屏障 ID。补发时沿用这个 ID。 |
| `0` | `userId`，这个系统命令没有用户发起者。字段是基本类型 `long`，这里用 `0` 占位。 |
| `HotCommand.Kind.BARRIER` | `type`，消费者按它进入屏障分支。 |
| `null` | `targetId`，这个命令没有要取消的订单或要退出的候补记录。字段是可为空的 `Long`。 |
| `state.generation()` | `generation`，携带构造消息时场次的代次。当前屏障分支用屏障 ID 和时间判断，普通命令的代次检查在后面。 |
| `clock.millis()` | `admittedAt`，构造屏障时的应用时间。消费者核对屏障最早发送时间时，用的是 RabbitMQ 消息块的 `storedAt`。 |
| `Long.MAX_VALUE` | `publishBefore`，用最大 `long` 值填入发送截止字段。屏障分支没有读取此字段，也不会检查普通用户命令的发送窗口。 |

消费者先核对接管编号和消费位置，再按 `type` 处理屏障。`requestId` 匹配当前 `barrierId` 且 `storedAt >= barrierAfter` 时，根据排空阶段更新 MySQL 的 `phase`。之后记录消息位置并返回。因此屏障会跳过后面的用户 ID 校验、订单操作和申请结果插入。[HotCommand 字段](../../../src/main/java/com/localhub/hotreservation/domain/HotCommand.java#L4) · [屏障分支](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L84)

### 最后检查候补维护、自动暂停和日志退役

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=408-437
```

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=439-451
```

`READY` 场次有人候补，且有余量或场次已经开始时，维护任务发送 `MAINTAIN`。`UUID.nameUUIDFromBytes()` 根据场次 ID 和当前秒生成稳定申请号，同场次、同一秒的多个实例会生成同一个号。消息仍由 Stream 消费者按顺序处理。处理器根据场次状态决定转正、过期或失败。同一申请号的重复消息可以复用已有结果。[候补维护处理](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L214)

如果本轮没有进入发送 `MAINTAIN` 的分支，且已经超过场次开始时间加发送窗口，就调用 `beginPause(id, false)` 发起正常排空。已经 `PAUSED` 的场次，等结束超过七天后加锁复查，改成 `RETIRING`。下一轮再走前面删除日志的分支。
## E settle 怎样把 MySQL 结果结算到 Redis

假设场次 `5371` 有 100 个名额，预约 A 准入后，Redis 用 `100 − 1 = 99` 计算可继续受理的额度。MySQL 建单成功，把实际余量扣到 99。维护任务拿到这个结果后调用 `settle()`，把 Redis 改成 `99 − 0 = 99`。它同步数据库余量，同时结清 A 原来的临时预占。[维护任务](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L382)

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java lines=155-167
```

`redis.execute(SETTLE, keys(...), ...)` 把当前场次的五个 Redis 键和一条 `HotResult` 的数据传给脚本。Lua 的数组从 1 开始编号。`KEYS[1..5]` 依次是 `state`、`requests`、`users`、`publish-pending`、`inflight`。`ARGV[1..5]` 依次是代次、申请号、Stream 位置、处理后的余量和候补人数。Java 只把脚本返回的整数 `1` 解释为 `true`。[键顺序](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java#L46)

```lua src=src/main/resources/lua/hot-reservation-settle.lua lines=1-37
```

1. **确认能结算。** 结果的 `generation` 要和 Redis 当前代次相同，五个场次键也必须齐全，否则脚本返回 `0`。
2. **只用更新的结果刷新快照。** `balanceSnapshotOffset` 记录 Redis 余量和候补人数快照对应的 Stream 位置。预热时用 MySQL 的 `processed_offset` 初始化它。结算时，`tonumber()` 将两个位置转成数字再比较。假设快照已更新到 `44`，位置 `43` 晚到时仍可结算对应预占。余量和候补人数继续采用位置 `44` 的结果。[初始化参数](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L238)
3. **按申请号结清一次。** `ZREM inflight 申请号` 返回移除的成员数。第一次移除 A 时返回 `1`，脚本读取 `cmd:<申请号>` 的原 JSON，通过 `cjson.decode()` 取出命令类型与用户。若 A 是 `RESERVE`，用 `HINCRBY` 将 `pendingCount` 减一。`users` 仍指向 A 时才删该用户的在途索引，避免误清另一笔申请。重复结算时 A 已不在集合里，`ZREM` 返回 `0`，这块会跳过。[Redis ZREM](https://redis.io/docs/latest/commands/zrem/)
4. **收尾。** 把申请号从 `publish-pending` 移除，在 `requests` 写 `done:<申请号> = 1`，再返回 `1`。去重靠 `ZREM` 的结果。这段脚本写入 `done`，并未用它作扣减条件。

Lua 让这些更新在 Redis 内一次执行，其他 Redis 命令无法插在更新余量和结算预占之间。MySQL 的 `redis_synced` 由维护任务在脚本成功后另行批量更新。如果脚本成功后应用退出，MySQL 可能仍是 `FALSE`。后续再跑同一笔，已被移走的在途成员不会再次扣减 `pendingCount`。[Redis Lua 执行语义](https://redis.io/docs/latest/develop/programmability/eval-intro/) · [批量标记 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml#L96)

同样假设期间没有其他申请。如果 A 在业务事务里失败，MySQL 余量仍是 100。脚本同步这个实际结果并移除 A 的预占，Redis 便从 `100 − 1` 回到 `100 − 0`。成功和失败都可以结算，余量取自各自的数据库结果。
