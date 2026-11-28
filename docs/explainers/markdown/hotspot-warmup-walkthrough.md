---
title: 从打开活动 1606 到预约场次 5371
template: doc
lang: zh
---

LocalHub 的热点预热分两条流程。**读侧提前准备页面要显示的活动资料，写侧提前建立可以受理预约的场次状态。** 以活动 `1606` 和它的场次 `5371` 为例，用户先打开详情，再提交预约。两次操作各自使用预热成果。活动 `1607` 和场次 `5375` 走同样的分工。[项目配置与说明](../../../README.md)

下面假设两个功能已启用，场次 `5371` 有 100 个余量，候补队列为空。两个 Job 独立运行。阅读时先看它们各自准备了什么，再看访客请求怎样使用这些结果。

## A 哪些任务会启动

| 配置 | ID 类型 | 作用 |
| --- | --- | --- |
| `localhub.activity.detail-warmup` | 活动 ID，例如 `1606`、`1607` | `activity-ids` 决定哪些活动走短时详情快照。`enabled` 控制定时展示资料 Job |
| `localhub.hot-reservation` | 场次 ID，例如 `5371`、`5375` | `enabled` 打开热点预约功能和预热任务，`session-ids` 指定场次 |

基础配置下两个 Job 都关闭，读侧名单为空，写侧名单配置了 `5371`、`5375`。读侧属性类在名单缺失时使用空列表，有名单时用 `distinct()` 去重。配置类始终绑定属性，只在读侧开关为 `true` 时导入 Job、启用这处定时配置。[基础配置](../../../src/main/resources/application.yml#L45) · [读侧配置类](../../../src/main/java/com/localhub/activity/config/PublicActivityDetailWarmupConfiguration.java#L13) · [名单绑定](../../../src/main/java/com/localhub/activity/config/PublicActivityDetailWarmupProperties.java#L15)

## B 定时 Job 怎样提前装好活动展示资料

```java src=src/main/java/com/localhub/activity/job/PublicActivityDetailWarmupJob.java lines=36-49
```

启用后，第一轮调度延迟一秒。`fixedDelay` 从上一轮结束算起，默认再等一分钟。[Spring 调度文档](https://docs.spring.io/spring-framework/reference/integration/scheduling.html)

`warm()` 逐个调用 `selectPublishedDetailVersionById()`，取得已发布活动的资料版本。活动、分类和场馆的更新时间以及两个关联 ID 参与版本计算。[版本查询 SQL](../../../src/main/resources/mapper/ActivityMapper.xml#L209)

没有版本就跳过该活动。有版本时，把完整资料查询作为 `Supplier` 传给 `warmIfNeeded()`。等到需要刷新时，`load.get()` 才执行这条查询。

```java src=src/main/java/com/localhub/activity/service/impl/PublicActivityDetailCacheImpl.java lines=103-128
```

`detailKey()` 生成 `localhub:cache:activity:{1606}:detail:<version>`。请求回源和定时预热共享这个键。Job 另外用 `:warmup-lease` 后缀生成租约键。两个键共用 `{1606}`，可以在 Redis Cluster 上被同一段 Lua 操作。`UUID.randomUUID()` 为本次申请生成令牌，脚本返回 `1` 才继续查完整资料。[申请租约脚本](../../../src/main/resources/lua/claim-public-activity-detail-warmup.lua)

申请脚本先用 `PTTL` 看资料键还剩多久。超过两分钟就跳过。缺失或临近过期时，`SET ... NX PX` 在租约键不存在的前提下写入令牌，租期 30 秒。两台应用同时处理同一版本时，版本查询仍会各做一次，租约让完整资料刷新集中到抢到资格的实例。[预热参数](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailCacheImpl.java#L28)

查回来的资料必须与最初版本相同。发布脚本再检查租约令牌和资料键 TTL。若访客请求已填好缓存，且有效期超过两分钟，就保留访客的结果。否则写入 JSON，有效期为 10 分钟加 0 到 120 秒的随机值。[发布预热资料脚本](../../../src/main/resources/lua/publish-public-activity-detail-warmup.lua)

正常发布流程会释放租约。资料消失、版本变化或查库失败时，未释放的租约靠到期回收。

具体看一次冷启动。假设两台应用都查到 `1606` 的版本 `v1`，对应的资料键为空。实例 A 拿到 `v1` 的 30 秒租约，实例 B 在申请失败后结束本次刷新。A 查完并写入 `detail:v1` 后，两个实例都能用这份展示资料。以后管理员修改活动，下一次查询拿到 `v2`，就会改读 `detail:v2`，旧键按原 TTL 到期。[业务读路径](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailCacheImpl.java#L53)

## C 访客打开活动 1606 时怎样用到预热

```flow
GET 活动详情 -> {已配置为热点且无外层事务？}
{已配置为热点且无外层事务？} -> {5 秒快照命中？}: 是
{已配置为热点且无外层事务？} -> MySQL 查发布状态、版本和场次: 否
{5 秒快照命中？} -> 过滤已开始或已截止的场次并返回: 命中
{5 秒快照命中？} -> MySQL 查发布状态、版本和场次: 回源
MySQL 查发布状态、版本和场次 -> 读当前版本的展示资料缓存
读当前版本的展示资料缓存 -> 组装详情: 命中
读当前版本的展示资料缓存 -> MySQL 查完整展示资料 -> 组装详情: 未命中
```

`ActivityServiceImpl.getPublishedActivityDetail()` 把原来的读库流程交给 `PublicActivityDetailSnapshotImpl.getOrLoad()`。热点快照命中时直接返回组装好的详情。`withSessionsVisibleAt(now)` 会按当前时间过滤已开始或预约截止的场次。快照里的余量来自生成时的查询，预约时会重新按写侧规则判断。[详情服务入口](../../../src/main/java/com/localhub/activity/service/impl/ActivityServiceImpl.java#L141) · [场次时间过滤](../../../src/main/java/com/localhub/activity/dto/PublicActivityDetailResponse.java#L55)

快照未命中时，请求尝试申请 5 秒租约。拿到租约的请求走只读事务回源，先查活动可见性、版本和实时场次，再按版本读展示资料。这时 Job 预热好的资料能省去完整资料 SQL。没抢到租约的请求等 25 毫秒再读一次，仍未命中便回源响应。这个分支只返回结果，发布资格留给租约持有者。[快照读取和回源](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailSnapshotImpl.java#L70)

发布时，Lua 核对令牌，将租约剩余时间作为快照 TTL。比如从抢到租约到查完用掉 2 秒，快照最多再保留约 3 秒。活动编辑或取消、公开场次新增或改期、取消时，相关管理路径会在提交后删除快照和租约。正在回源的旧请求随后会因令牌不匹配而跳过发布。手动预热脚本发的是同一个详情 GET，因而也会经过当前配置下的这条路径。[发布快照](../../../src/main/resources/lua/publish-public-activity-detail-snapshot.lua) · [提交后失效](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailSnapshotImpl.java#L139) · [手动请求脚本](../../../scripts/warm-public-activity-details.ps1)

| 访客到达时的缓存状态 | 这次详情请求查几次 MySQL |
| --- | --- |
| 完整快照命中 | 0 次，服务直接取快照 |
| 快照未命中，Job 已预热当前版本 | 1 次，查发布状态、资料版本和场次 |
| 快照和当前版本的资料都未命中 | 2 次，再查完整展示资料 |

例子里第一次打开 `1606`，通常用预热资料加本次场次查询组装页面。接下来几秒内，第二位访客才有机会命中这份完整快照。两个租约各约束一次写入。30 秒租约协调定时 Job 写展示资料，5 秒租约协调请求写完整快照。[活动详情回源方法](../../../src/main/java/com/localhub/activity/service/impl/ActivityServiceImpl.java#L146)

## D 场次 5371 怎样进入预约准备状态

[HotReservation 完整源码导读](../html/hotreservation-code-guide.html)覆盖包内的接口、实现、数据对象、配套脚本和测试。

```sequence num
预热 Job -> MySQL: 锁活动与场次，建立 INITIALIZING 控制行
预热 Job -> RabbitMQ Stream: 确保该场次的日志及生产和消费入口
预热 Job -> MySQL: 重新加锁，读取实际余量和候补人数
预热 Job -> Redis: 按代次初始化场次状态和申请索引
预热 Job -> MySQL: 记录 READY，或因活动与场次状态变化而暂停
```

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=152-181
```

`HotReservationWarmupJob.warmup()` 遍历数据库热点名单与初始配置合并后的列表，每个场次单独处理。`lifecycle.warmup(id)` 先用事务按活动、场次顺序加锁。第一次接管时，要求活动已发布、场次为 `SCHEDULED`，且预约尚未截止。[写侧 Job](../../../src/main/java/com/localhub/hotreservation/job/HotReservationWarmupJob.java#L26)

通过后，`mapper.initializeState()` 幂等插入 `hot_session_control`。新行的阶段是 `INITIALIZING`，`generation` 从 `1` 开始，消费进度从 `-1` 开始。再跑一次初始化 SQL 也只保留已有控制行。此后这条控制行让普通同步预约路径能识别该场次已交由热点流程管理。[控制表 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml#L64) · [普通入口校验](../../../src/main/java/com/localhub/activitysession/mapper/ActivitySessionMapper.java#L32)

控制行提交后，`attach()` 确保场次自己的 RabbitMQ Stream 已建立，并挂上生产者与消费者。日志是按顺序保存申请的地方。多个应用可以挂到同一个场次，活跃消费者从 MySQL 保存的 `processedOffset + 1` 接着读。建立日志后再开启一个事务，重新锁定场次并确认控制行仍为 `INITIALIZING`，然后读取数据库余量、候补人数和时间边界。[挂接日志](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L358) · [Stream 生产与消费入口](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L75)

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=183-209
```

`cache.initialize(...)` 的数据来自这次加锁读到的场次。`millis(...)` 把预约开始、截止和场次开始时间转成时间戳，以便 Redis 直接比较。记录 `READY` 前还会重新确认活动和场次仍可公开预约。如果期间状态变化，代码会暂停 Redis 入口，并把控制行更新为 `PAUSED`。进入 `READY` 后，实际提交还要过预约窗口检查。

## E Redis 建了什么，为什么重复预热不会恢复已占额度

五个键的前缀都是 `localhub:reservation:{5371}:`。假设场次有 100 个名额、无人候补，用户 `42` 提交预约，申请号简称 `A`。

| 键后缀与类型 | 存什么 | 这笔预约的例子 |
| --- | --- | --- |
| `state` · Hash | 场次准入状态，包括阶段、代次、预约窗口和直接预约预占数。另存余量、候补人数及其对应的 Stream 位置。 | `dbRemaining=100`、`waiting=0`、`pendingCount=1`，可继续受理 `100 − 1 = 99` 笔直接预约。 |
| `requests` · Hash | 按申请号保存命令正文和处理标记。 | `cmd:A` 保存命令 JSON。发布确认后写 `accepted:A=1`，结算时写 `done:A=1`。 |
| `users` · Hash | 用户 ID → 在途申请号。用于拦住同一用户用不同申请号同时提交预约或加入候补。 | 字段 `42` 指向 `A`。结算时，仍指向 `A` 才删除。 |
| `publish-pending` · Sorted Set | 待发布或尚未收到发布确认的申请号，分数是登记时间。 | 维护任务从这里找到 `A`，再到 `requests` 取命令补发。确认后移出。 |
| `inflight` · Sorted Set | 尚未从 Redis 结算移除的用户申请号，分数也是登记时间。 | 发布确认后，`A` 仍在这里。结算时成功移除它，才按命令类型释放预占。 |

### 同一个申请号怎样串起五个键

```sequence num
准入 -> Redis: 保存 A 的命令和用户索引
准入 -> Redis: A 加入两个集合，预约预占数加一
发布确认 -> Redis: 标记 accepted，A 移出待发布集合
结算 -> Redis: 采用 MySQL 结果，A 移出在途集合并结清预占
结算 -> Redis: 清理用户与待发布索引，标记 done
```

`requests` 保存申请内容，`users` 能从用户找到申请，两个有序集合能从处理阶段找到申请。发布确认先于结算时，A 会先同时出现在两个集合里，再只留在 `inflight`。如果确认迟到而结算已经完成，结算脚本也会清掉待发布索引。[登记 Lua](../../../src/main/resources/lua/hot-reservation-admit.lua#L15) · [确认 Lua](../../../src/main/resources/lua/hot-reservation-accepted.lua) · [结算 Lua](../../../src/main/resources/lua/hot-reservation-settle.lua#L25)

`inflight` 包含各种待结算用户命令，`pendingCount` 只统计预占名额的 `RESERVE`。例如 A 申请预约后，另有一笔取消命令 B 登记。此时 `inflight` 可以包含 A、B 两笔，但 `pendingCount` 仍为 1。消费者处理后的业务结果由 MySQL 保存。

### 为什么要放在同一个槽

Redis Cluster 用每个键中的 `{5371}` 计算哈希槽，所以五个键落在同一个槽。准入 Lua 可以在一次执行中检查 `state`、登记命令、建立索引和预占名额。结算 Lua 也可以一起更新余量和释放预占，其他 Redis 请求无法插在两步之间。[键的顺序](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java#L46) · [Redis Cluster 哈希标签](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/#hash-tags) · [Redis Lua 执行语义](https://redis.io/docs/latest/develop/programmability/eval-intro/)

```lua src=src/main/resources/lua/hot-reservation-initialize.lua lines=1-33
```

### 初始化时为什么有下划线

假设 `generation = 1`，场次刚预热，还没有人提交申请。`KEYS[2]` 到 `KEYS[5]` 的内容如下。

| 键 | 初始化后存的内容 | 用途 |
| --- | --- | --- |
| `requests` | Hash 字段 `_generation = 1` | 保留申请表的键。真实命令随后用 `cmd:<申请号>` 存入。 |
| `users` | Hash 字段 `_generation = 1` | 保留用户索引的键。真实字段随后使用数字用户 ID。 |
| `publish-pending` | 一个成员 `_`，分数 `0` | 保留待发布集合。真实申请的分数是登记时间。 |
| `inflight` | 一个成员 `_`，分数 `0` | 保留在途集合。业务计数时要减去这个成员。 |

`_generation` 和 `_` 是项目自己选的占位名。`HSET` 写入的是字段名和字段值，`ZADD` 写入的是分数和成员。`_generation` 保存初始化时的代次，实际代次校验读取 `state.generation`。一个 Hash 或有序集合删掉最后一项后，Redis 会删除对应的键。保留占位能让代码区分「目前没有申请」和「这组状态丢了键」。[Redis HDEL](https://redis.io/docs/latest/commands/hdel/) · [Redis ZREM](https://redis.io/docs/latest/commands/zrem/) · [项目健康检查](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java#L73)

只有 `_` 时，`ZCARD(inflight)` 是 `1`，准入脚本减一后得到真实在途数 `0`。申请 A 加进来后，集合有两个成员，减一后得到 `1`。在待发布集合里，分数为 `0` 的 `_` 排在所有按当前时间登记的申请前面。`pending()` 从索引 `1` 开始读取，跳过排在索引 `0` 的占位成员。[准入计数](../../../src/main/resources/lua/hot-reservation-admit.lua#L11) · [待发布读取](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java#L151)

`HotReservationCacheImpl.initialize()` 把五个同槽键和数据库读出的值交给 Lua。脚本先比较 `generation`。同一代或更旧的初始化直接跳过。新代允许删除上一代数据，写入 `READY` 和初始状态。[键定义与初始化参数](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java#L36)

例如 A 已经预占一笔，Redis 的 `pendingCount` 为 1。第二台应用重跑 Job 时，MySQL 控制行若已是 `READY`，就跳过初始化。若 MySQL 尚未记录 `READY`，Redis 也拒绝重复初始化同一个代次，从而保住这次预占。两个有序集合用占位成员保留结构，让健康检查可以区分集合为空和键丢失。

`READY` 表示已完成这轮准备，预约时间仍由入口检查。恢复需要新代次时，先用屏障确认旧申请处理到了安全位置，再读取 MySQL 的当前余额重建。`resume()` 会增加 `generation`，把阶段改回 `INITIALIZING`，然后复用 `warmup()`。[恢复和维护入口](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L133)

## F 用户点下预约后，预热结果怎样被用上

假设场次 `5371` 已进入预约窗口，数据库有 100 个余量、没有候补，也没有待结算的预占。用户带 JWT 和自己的申请号，调用 `POST /api/hot-sessions/5371/commands` 提交 `RESERVE`。服务先查申请号是否已有持久结果，再调用 Redis Lua。[受理服务](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java#L36)

脚本检查阶段、时间、候补和额度。符合条件就把 `pendingCount` 从 0 加到 1，并登记申请。数据库余量快照仍是 100，可继续受理的直接预约数变成 99。[准入脚本](../../../src/main/resources/lua/hot-reservation-admit.lua)

服务把命令发到场次 Stream，收到持久发布确认才返回 `202 ACCEPTED`。消费者随后在 MySQL 事务里处理预约，保存结果和消费位置。维护任务再用结算脚本同步数据库余量并清除这笔预占。成功建单后，数据库余量变为 99，`pendingCount` 回到 0。用户可凭原申请号查询最终结果。[正式处理事务](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L71) · [Redis 结算脚本](../../../src/main/resources/lua/hot-reservation-settle.lua)

### 从 100 到 99，每一步动了哪个数字

以下只跟踪这一笔申请，假设期间没有其他请求或候补变更。

| 时点 | MySQL 实际余量 | Redis `dbRemaining` | Redis `pendingCount` | Redis 可继续受理 |
| --- | ---: | ---: | ---: | ---: |
| 场次预热完成 | 100 | 100 | 0 | 100 |
| Redis 预占完成 | 100 | 100 | 1 | 99 |
| Stream 确认，入口可以返回 `202` | 100（假设此时消费者尚未提交） | 100 | 1 | 99 |
| MySQL 建单已提交，结果尚未同步 Redis | 99 | 100 | 1 | 99 |
| Redis 完成结算 | 99 | 99 | 0 | 99 |

Redis 准入比较的是 `dbRemaining` 和 `pendingCount`。第一行两者相减得 100，预占后变成 `100 - 1 = 99`。随后 MySQL 确认扣掉一个名额，结算脚本把 Redis 余量改成 99，同时解除那次临时预占，所以仍可受理 99 笔。[准入计算](../../../src/main/resources/lua/hot-reservation-admit.lua#L15) · [结算计算](../../../src/main/resources/lua/hot-reservation-settle.lua#L4)

### 申请号、代次和消费位置各管什么

- `requestId` 标识用户的一次申请。`submit()` 先查 MySQL 是否已有持久结果。发送确认未返回时保留同一个申请号查询或重试，避免把一次操作提交成两笔。[申请号查询](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java#L59)
- `generation` 标识场次当前使用的那一批受理状态。消费者检查命令是否属于当前代次。恢复后用新代次重建 Redis，旧命令无法进入新一轮预约操作。[消费时的代次检查](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L99)
- `processedOffset` 记录已处理到 Stream 哪个位置。处理一个申请时，消费者在同一事务内保存结果和位置。`consumerFence` 则标识当前接管消费的资格，旧消费者回来时会被事务内的检查拦住。[消费者身份和位置检查](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L67) · [结果和位置写入](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L141)

`reserve()` 在数据库里检查候补和重复预约，然后交给 `createOrder()` 扣减实际余量并插入正式订单。如果业务拒绝，代码回滚到保存点，保留处理该条申请的事务，写入 `FAILED` 和失败原因。用户查到 `SUCCEEDED` 时，结果里的 `businessId` 才对应已提交的订单。[预约和建单代码](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L180) · [失败结果处理](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L132)

`1606` 的详情缓存决定页面展示什么。`5371` 的写侧状态负责入口预占，Stream 负责保存已受理的申请，MySQL 决定订单是否最终成立。项目已有测试覆盖读侧命中与提交后失效，以及写侧预热、两实例与恢复。本讲解核对了源码和已有记录。[读侧测试](../../../src/test/java/com/localhub/activity/service/impl/PublicActivityDetailCacheIT.java) · [写侧测试](../../../src/test/java/com/localhub/hotreservation/HotReservationIT.java) · [已有写侧验证记录](hot-reservation-write-warmup.md)
## G RabbitHotCommandLog 怎样把申请交给消费者

`RabbitHotCommandLog` 实现 `HotCommandLog`，是热点预约和 RabbitMQ Stream 之间的接入层。它负责为场次准备日志、把 `HotCommand` 发进去、接收日志里的消息，再调用 `HotReservationProcessor`。例如场次 `5371` 默认使用 `localhub.hot.5371`，场次 `5375` 使用自己的 Stream。每条 Stream 保存该场次的有序命令，消费进度由 MySQL 记录。[接口](../../../src/main/java/com/localhub/hotreservation/messaging/HotCommandLog.java) · [Stream 配置](../../../src/main/resources/application.yml#L45)

```sequence num
预热流程 -> RabbitHotCommandLog: ensure 5371
RabbitHotCommandLog -> RabbitMQ: 准备场次 Stream、生产者和消费者
预约服务 -> RabbitHotCommandLog: publish 预约命令 A
RabbitHotCommandLog -> RabbitMQ: 发送 A 的 JSON
RabbitMQ --> RabbitHotCommandLog: 发布确认
RabbitHotCommandLog --> 预约服务: 确认成功，可返回 202
RabbitMQ -> 消费回调: 投递 A，携带 offset
消费回调 -> MySQL 处理器: process A，传入 offset、块时间和接管编号
MySQL 处理器 --> 消费回调: 提交结果和消费进度后返回
```

图中确认发布和处理消息是两条独立的路径。两者可以并发推进，消费者无需等待 HTTP 响应已经发给用户。

### 先认清谁会同时使用这个类

预热任务调用 `ensure()` 准备资源，HTTP 请求调用 `publish()` 发布申请，维护任务也能调用它补发。RabbitMQ 客户端负责触发确认、接管和消息处理回调。应用停止或场次退役时，清理代码可能与这些操作交错运行。

```java src=src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java lines=20-47
```

构造器接收配置、业务处理器和 JSON 转换器，并从 Spring 配置取得 RabbitMQ 登录信息。`Environment` 是复用的 Stream 客户端环境，生产者和消费者通过它创建。

| Java 写法 | 在这里具体做什么 |
| --- | --- |
| `ConcurrentMap` / `ConcurrentHashMap` | 三张表都以场次 ID 为键，分别保存生产者、消费者和消费者的共享编号对象。`publish()` 可以在其他线程 `put()`、`remove()` 时 `get()`。单次操作线程安全；先判断、再创建、再写入这个整体由 `synchronized` 保护。 |
| `synchronized` | `ensure()`、`delete()`、`close()` 和 `environment()` 锁同一个 `this`。同一个对象的这些方法互斥。锁可重入，所以 `ensure()` 里再调 `environment()` 时，当前线程可以继续执行。 |
| `volatile closed` | 关闭时写入 `true`，消费回调下次读时能看到，进而退出循环。已经进入的数据库操作按自己的流程返回。 |
| `volatile environment` | 声明引用的可见性。当前代码里的创建、获取和关闭已在同一实例锁下执行，多步初始化由该锁保护。 |
| `AtomicLong fence` | 同一消费者的接管回调、消息回调和清理代码共享这个对象。`get()`、`set()` 各自原子且有可见性。本地编号变化后，旧回调会停止重试；真正写库前还有数据库校验。 |

例如清理线程可以在 HTTP 线程取到生产者后把它关闭。`ConcurrentHashMap` 保证表里的读写安全，已取出的生产者引用能否完成发送仍看客户端结果。`publish()` 没有持有实例锁等待确认，多个请求可以各自等待。[Java 21 线程与锁](https://docs.oracle.com/javase/specs/jls/se21/html/jls-17.html) · [ConcurrentHashMap](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/ConcurrentHashMap.html) · [AtomicLong](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/atomic/AtomicLong.html)

### 预热调用 ensure 时准备了什么

```java src=src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java lines=52-77
```

```java src=src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java lines=82-107
```

`environment()` 在第一次需要时建立 Stream 客户端环境，后续复用。默认从 `stream-host`、`stream-port` 连接，配置了 `stream-nodes` 时则使用多个引导地址。它复用 Spring RabbitMQ 配置中的用户名、密码和虚拟主机。`maxConsumersByConnection(1)` 限制每条消费连接承载一个消费者；场次跨实例的单活由后面的 `singleActiveConsumer()` 管理。[客户端环境与配置](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L52)

`ensure(5371)` 把配置前缀和场次 ID 拼成日志名。当前 JVM 尚未为该场次建生产者时，它请求创建 Stream，再把生产者保存到 `producers`。

`initialMemberCount` 指初始化时请求的 Stream 成员总数，包含 leader 和其他副本。默认请求三个成员；实际成员数可从部署环境查询。`ensure()` 上的 `synchronized` 则负责协调同一个 Java 实例里同时发起的初始化。[准备日志与生产者](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L82) · [RabbitMQ Stream 复制说明](https://www.rabbitmq.com/docs/streams#replication)

### publish 怎样告诉入口「申请已受理」

```java src=src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java lines=192-217
```

每次 `publish()` 都创建自己的 `CompletableFuture<Boolean>`。它起初没有结果。`status -> ...` 是交给客户端的回调，引用这次调用的 `confirmed`。回调执行 `complete(true)` 或 `complete(false)` 后，调用方的 `get()` 就能取到值。

先完成的一次确定结果。创建这个 Future 本身不会启动线程。[Java 21 CompletableFuture](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/CompletableFuture.html)

例如确认先于 `get()` 到达，`get()` 立即返回。超过默认的 `2000ms` 时，`get()` 抛出 `TimeoutException`，结束本次等待。已发出的消息仍可能入日志，晚到的回调仍可完成这个 Future。`ExecutionException` 表示 Future 以异常结束，当前确认回调走的是填入布尔值的普通完成路径。

`InterruptedException` 表示等待线程被请求中断。抛出异常时中断标记会清除，代码调用 `Thread.currentThread().interrupt()` 把标记补回去，再返回 `false`。[Java 21 Thread](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/Thread.html)

`publish(command)` 用 `command.sessionId()` 选生产者。找不到生产者就返回 `false`。找到后，`writeValueAsBytes()` 把整个命令转成 JSON 字节，`addData()` 把字节放进消息体。`send()` 注册异步确认回调，收到确认时用 `status.isConfirmed()` 完成 `CompletableFuture`。调用线程用带超时的 `get()` 等这个结果。[发布源码](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L192) · [客户端发布确认](https://rabbitmq.github.io/rabbitmq-stream-java-client/stable/htmlsingle/#publishing-messages)

生产者还限制同时未确认的消息数量。达到上限后，`enqueueTimeout` 约束等待入队的时间，`confirmTimeout` 配置客户端对未确认消息的超时。代码中的 `Future.get()` 则单独约束调用方等回调的时间。它从 `send()` 返回后开始等，配置值不能直接当成整段 HTTP 请求的耗时上限。[客户端生产者参数](https://rabbitmq.github.io/rabbitmq-stream-java-client/stable/htmlsingle/) · [生产者配置](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L99)

收到正向确认后，预约服务可将申请标为 `ACCEPTED`。返回 `false` 时，入口按 `UNKNOWN` 处理。比如 Broker 已经保存消息，但确认迟到，调用方仍会超时。保留原申请号查询或重试，消费者会按场次和申请号查已有结果。发布确认代表日志受理，最终的 `SUCCEEDED` 或 `FAILED` 来自处理事务。[入口处理确认](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java#L100) · [消费者查重](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L89)

### 消费者接管时怎么知道从哪里继续

```java src=src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java lines=109-134
```

`consumers` 按场次缓存本实例的消费者。各实例在同一条 Stream 上使用相同名称 `localhub-hot-processor`，并调用 `singleActiveConsumer()`。RabbitMQ 在这一组里选一个活跃消费者，其余等待接管。`noTrackingStrategy()` 关闭客户端替应用向 RabbitMQ 保存偏移量的策略。LocalHub 从 MySQL 的 `processed_offset` 恢复。[RabbitMQ 单活消费者](https://www.rabbitmq.com/docs/streams#single-active-consumer) · [使用外部存储跟踪 offset](https://rabbitmq.github.io/rabbitmq-stream-java-client/stable/htmlsingle/)

`consumerUpdateListener` 每次先把本地 `AtomicLong` 置为 `-1`。失去活跃资格时就结束这次回调。成为活跃消费者时，`processor.claim(id)` 在事务里递增数据库的 `consumer_fence`，并读取当前控制行。比如 A 提交到 `42` 就退出，B 拿到新编号后返回 `OffsetSpecification.offset(43)`。

若 A 此前已经收到了消息，它带旧编号进入数据库事务时也会被拒绝。单活负责消息投递，数据库编号负责保护实际写入。[领取编号和进度](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L58)

### 收到消息后怎么处理，失败会怎样

```java src=src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java lines=135-160
```

```java src=src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java lines=161-185
```

假设位置 `43` 处理失败，回调保存的 `deliveryFence` 是 `8`。`Thread.sleep(1000)` 让当前回调线程等一秒。醒来后，`while` 再看应用是否关闭、`8` 是否大于零、共享的 `fence` 是否仍是 `8`。如果同一个消费者重新接管后拿到 `9`，旧回调仍保留原来的 `8`，会退出循环。

若另一台实例接管，本地编号可能还来不及变化。处理事务仍会核对 MySQL 中的编号，拦住旧回调。`AtomicLong` 管本进程里的协作，MySQL 管跨实例的写入资格。[事务内检查](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L71)

回调先记下本次投递的 `deliveryFence`，再将消息的 JSON 字节还原为 `HotCommand`。它核对命令的场次与 Stream 对应场次一致，随后把命令、`context.offset()`、`context.timestamp()` 和接管编号交给 `processor.process()`。`timestamp()` 是 RabbitMQ 的消息块时间。项目把它用于检查申请发送时限。

处理成功后调用 `context.processed()`，这是客户端处理通知，具体作用取决于流量控制策略。真正的恢复位置已经由处理事务写进 MySQL。[处理事务](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L67) · [客户端 1.13.1 回调 API](https://github.com/rabbitmq/rabbitmq-stream-java-client/blob/v1.13.1/src/main/java/com/rabbitmq/stream/MessageHandler.java)

业务处理器能把名额不足等拒绝写成 `FAILED` 并提交。若运行异常逃到回调，回调每隔一秒重试原消息，只要应用未关闭且本地接管编号仍相同。它保持当前处理顺序，持续失败也会挡住该场次后续消息。接到 `HotConsumerFencedException` 或线程中断时退出。新消费者会依据 MySQL 已提交的位置继续处理。[重试与退出代码](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L135) · [业务失败记录](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L132)

### 什么时候释放连接，什么时候删除整条 Stream

```java src=src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java lines=219-247
```

应用停止时，`@PreDestroy close()` 先设 `closed` 并清掉本地消费资格，再关闭客户端环境。场次进入 `RETIRING` 后，生命周期流程调用 `delete(id)`，它逐个移除并关闭本地消费者和生产者，再删除共享 Stream。其他实例已经删掉同一条日志时，`StreamDoesNotExistException` 会被当成清理已完成。[关闭与清理](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L220) · [清理调用方](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L274)
