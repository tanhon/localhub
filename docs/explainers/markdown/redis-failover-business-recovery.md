---
template: doc
theme: blueprint
lang: zh
title: Redis 副本接管后，LocalHub 怎么恢复业务和任务
subtitle: 普通预约、候补、通知、公开查询与热点预约
file: redis-failover-business-recovery
依据: 当前源码、隔离集群实测与官方文档
---

**Redis 副本接管负责恢复槽位访问。普通任务从 MySQL 续跑，已确认的热点命令从 RabbitMQ Stream 续跑。** 如果 Redis 状态发生回退，公开缓存可以回源重建，热点预约要先处理旧申请，再按 MySQL 的余量重建预占状态。

## A 原主突然掉线时，哪些数据可以恢复

假设原主刚收到热点场次的名额预占，下一条更新还未复制就宕机。副本接管后仍可能保有完整的键集合，却少了最近一次预占。原主的 AOF 用于从该节点的磁盘恢复。另一台机器接管用的是它已复制的数据。两种恢复方式对应的数据进度可能不同。 [Redis Cluster 写入安全](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/#write-safety) · [Redis 持久化](https://redis.io/docs/latest/operate/oss_and_stack/management/persistence/)

| 业务 | 持久数据或临时状态 | 原主掉线后的恢复点 |
| --- | --- | --- |
| 普通预约、取消、候补记录 | MySQL 中的订单、场次余量和候补状态 | 已提交结果保留。用户请求结果不明时，恢复后先查订单或候补记录 |
| 普通候补转正、到期结算 | MySQL 候补与场次状态，RabbitMQ 转正消息 | 后台从数据库状态继续扫描。启用消息链路时，已持久化的 Outbox 继续发布，未确认消费的消息可重投 |
| 站内通知 | MySQL Outbox 和通知表 | 扫描待处理事件或者接管过期领取。已提交的通知和已读状态可从数据库继续查询 |
| 公开查询 | MySQL 保存活动与分类，Redis 缓存展示结果 | Redis 不可用时回源。接管后核对分类和热点快照是否返回旧值，再按需定向失效和预热 |
| 热点预约、取消、候补 | Redis 临时预占与待发队列，RabbitMQ Stream 确认命令，MySQL 保存结果和消费位置 | 先挡住新命令，处理旧代已确认命令，再按 MySQL 重建 Redis |

受保护接口先经过认证，Redis 故障时可能返回 `503`。已经提交的后台任务依靠 MySQL、应用进程和 RabbitMQ 继续处理。启动脚本默认三主零从，故障切换用独立的三主三从集群。 [Redis Cluster 启动与恢复](../../../README.md) · [启动脚本](../../../scripts/start-local-redis-cluster.ps1)

## B 一笔普通预约取消后，转正和通知在哪一步接着跑

假设 A 取消预约，场次释放一个名额，B 正在候补。

```flow LR
取消预约 -> [(MySQL 取消和名额事务)]
[(MySQL 取消和名额事务)] -> [(MySQL 名额事件 Outbox)]
[(MySQL 名额事件 Outbox)] -> RabbitMQ 候补消息
RabbitMQ 候补消息 -> [(MySQL B 转正事务)]
[(MySQL B 转正事务)] -> [(MySQL 通知事件 Outbox)]
[(MySQL 通知事件 Outbox)] -> [(MySQL 站内通知)]
```

1. **取消提交。** A 的订单取消与名额归还一起提交。有候补且开启名额事件时，事务同时写 Outbox。提交后应用进程退出，待发布事件仍在 MySQL。 `src/main/java/com/localhub/reservation/service/impl/ReservationServiceImpl.java:209-284`
2. **发布与转正。** 发布任务领取 Outbox 事件后发 RabbitMQ，持有领取凭证才可回写。进程中断可在租约到期后重新领取。遇到确认不明时消息可能重发，消费者锁定同一事件，转正和事件 `DONE` 一起提交，随后才 ACK。已提交后再重投会命中已处理状态。候补扫描开启时，也会查 MySQL 中还有资格、还有余量的普通场次。 `src/main/java/com/localhub/outbox/job/OutboxPublicationJob.java:146-166` · `src/main/java/com/localhub/waitlist/service/impl/WaitlistAllocationMessageServiceImpl.java:83-107` · `src/main/java/com/localhub/messaging/consumer/WaitlistAllocationListener.java:86-117` · `src/main/java/com/localhub/waitlist/job/WaitlistAllocationJob.java:60-105`
3. **生成 B 的通知。** 转正时一起写 `WAITLIST_SUCCESS`，本地 Outbox 任务领取后在同一事务写通知、标记处理完成。进程在提交前退出，事务回滚，现有 30 秒任务租约到期后可重新领取。已到 `DEAD` 的事件按原因处理，再按现有流程人工重试。普通候补到期任务也会重新扫描 MySQL，已经结算的记录保留终态。 `src/main/java/com/localhub/outbox/service/impl/OutboxEventProcessingServiceImpl.java:70-129` · `src/main/java/com/localhub/waitlist/job/WaitlistMaintenanceJob.java:41-98` · `README.md:262`

发布列的 `CONFIRMED` 表示 RabbitMQ 确认收到发布。业务列的 `DONE` 表示对应业务事件已处理。若数据库扫描先转正，收到通知也只能说明转正成功。确认 RabbitMQ 实际处理过这笔任务，需要核对消费记录。 [RabbitMQ 发布确认和消费确认](https://www.rabbitmq.com/docs/confirms)

已经进入死信的消息当前可归档查询，自动重放待实现。候补窗口在故障期间到期时，按到期规则结算。 `docs/backlog.md:40` · `src/main/java/com/localhub/waitlist/mapper/WaitlistEntryMapper.java:53-77`

## C 公开查询如何恢复

- **分类。** Redis 不可用时回源 MySQL。若删除旧缓存的命令没复制，副本接管后旧分类可能重新命中，直到剩余 TTL 到期。接管后核对一条故障前刚修改的分类，发现旧值就定向使分类缓存失效。 `src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java:30-33` · `src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java:66-132`
- **活动详情。** 普通详情先从 MySQL 查发布状态、场次余量和资料版本。热点整页快照可直接命中，最长 5 秒。恢复后核对近期变更的热点详情，按需失效旧快照。预热可重新生成缓存，HTTP 成功时仍应确认目标缓存确实写入或命中。 `src/main/java/com/localhub/activity/service/impl/ActivityServiceImpl.java:142-157` · `src/main/java/com/localhub/activity/service/impl/PublicActivityDetailSnapshotImpl.java:33` · `src/main/java/com/localhub/activity/service/impl/PublicActivityDetailSnapshotImpl.java:70-103` · `scripts/warm-public-activity-details.ps1:18-24`
- **热点读名单。** 运行时覆盖的名单存在 Redis。若键丢失，系统使用启动配置的初始名单。有运行时覆盖时，按故障前的名单核对并补录。该名单只影响读侧策略，热点写场次仍看 MySQL。 `README.md:198-200`

## D 热点预约从哪个位置继续

假设一个热点场次只剩一个名额，用户提交申请 R。Lua 先在 Redis 预占，再尝试写该场次的 RabbitMQ Stream。三种结果对应三个恢复点。

| 故障时 R 已到哪一步 | 接管后怎么处理 |
| --- | --- |
| 只预占，发布超时，返回 `UNKNOWN` | 这笔可能已经入日志，也可能只存在于旧主 Redis。恢复后先按原 `requestId` 查结果。待发记录仍在时，现有任务可以补发。日志和待发记录都缺失时，保留原号与原参数，在恢复后重试 |
| 已收到 `202 ACCEPTED`，MySQL 还没落结果 | 业务受理已收到 Stream 确认。只要日志仍完整可读，消费者从 MySQL `processed_offset + 1` 接着处理 |
| MySQL 已提交，Redis 回写丢失或随副本一起回退 | 按申请号查 MySQL 终态。业务变更、终态和消费位置一起提交，重复读取不会重复扣名额。Redis 的预占和余额视图通过新一轮预热重建 |

[受理与查询](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java) · [Stream 发布](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java) · [消费事务](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java)

维护任务发现 Redis 缺键时启动排空重建。**实测落后副本的五个键都在且状态为 `READY` 时，会通过健康检查。** 已标记 `redis_synced=TRUE` 的结果也不会被普通回写扫描重放。这种回退要由外围先封写，再人工启动排空。 [状态健康检查](../../../src/main/java/com/localhub/hotreservation/service/impl/HotSessionStateCacheImpl.java) · [场次维护](../../../src/main/java/com/localhub/hotreservation/service/impl/HotSessionMaintenanceServiceImpl.java) · [回写扫描 SQL](../../../src/main/resources/mapper/HotReservationMapper.xml) · [隔离集成测试](../../../src/test/java/com/localhub/hotreservation/HotReservationIT.java)

## E 建议恢复顺序与验收标准

1. **封住受影响场次的新命令。** 在 Redis 之外停收各实例的场次新申请，保留结果查询、维护任务和 Stream 消费。管理 `pause` 先写 Redis，成功后才会在 MySQL 登记 `DRAINING`。 [暂停事务](../../../src/main/java/com/localhub/hotreservation/service/impl/HotSessionLifecycleServiceImpl.java)
2. **接管后排空旧代。** 确认槽位和客户端恢复后调用管理员 `pause`。核对 MySQL 的 `phase`、`generation`、`processed_offset` 和待发统计。消费者处理到屏障后才进入 `PAUSED`。回退后待发为零时，`UNKNOWN` 仍须按原号查询。 [屏障发布](../../../src/main/java/com/localhub/hotreservation/service/impl/HotSessionMaintenanceServiceImpl.java) · [屏障消费](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java)
3. **重建后开放。** 调用 `resume` 推进代次，以 MySQL 余量、候补数和消费位置初始化 Redis。验证旧申请可查、原号重试去重，再开放新申请。普通候补扫描会跳过这些热点场次。 [恢复流程](../../../src/main/java/com/localhub/hotreservation/service/impl/HotSessionLifecycleServiceImpl.java) · [普通候补分配](../../../src/main/java/com/localhub/waitlist/service/impl/WaitlistAllocationServiceImpl.java)

长期数据保护以 **MySQL 备份与恢复演练**和 **RabbitMQ Stream 实际副本、持久存储及日志保留**为重点。Stream 保留窗口须覆盖故障处理加积压消费。当前协议允许用户携原号重试 `UNKNOWN`。将来若要求这类仅在 Redis 预占过的申请也能由后台自动捞回，应在对外承诺前持久化完整命令，再由后台补发。 [RabbitMQ Streams 数据安全与保留](https://www.rabbitmq.com/docs/streams) · `README.md:202-217`

## F 四组隔离集群实测

2026-11-29 在一台 Windows 11 主机实测。Redis 8.10.0、MySQL 9.7、RabbitMQ 4.4.0 和 Lettuce 7.5.2.RELEASE。MySQL 使用按当前 schema 新建的独立测试库。普通候补使用独立 AMQP broker，热点目标 Stream 的三份副本均在线。

默认启动使用隔离的 `LOCALAPPDATA`，验证了 7001–7003 的三主零从建群、同目录重启、原节点 ID 和 AOF 测试值保留。三主三从两种模式均验证了六节点角色、`cluster_state:ok` 和各节点的自动提升设置。

下表从强杀旧主开始计时，单位为毫秒。槽位恢复以预期主节点角色及 `cluster_state:ok` 为准。Lettuce 时间取探针首次成功，部分探针并行轮询，几十毫秒的先后差是观察误差。JWT 分支 B 的客户端时间包含应用换密钥重启和初始化 `ready`。

| 场景 | 槽位恢复 | Lettuce 首次成功 | 业务完成 | 通过依据 |
| --- | ---: | ---: | ---: | --- |
| 自动提升，分类与活动详情 | 5360 | 9313 | 9688 | 37 次分类请求回源。旧分类被读出，执行现有 Lua 后回填并命中。普通详情切到新资料版本，热点快照过期后重建 |
| 自动提升，普通候补与通知 | 5360 | 9422 | 4453 | 转正和通知先于槽位恢复。重复取消和重投验证在 10125 毫秒完成 |
| 自动提升，热点状态回退 | 5917 | 9283 | 15898 | 五键齐全，先排空旧代再按 MySQL 重建。15670 毫秒到达 `PAUSED` |
| 禁止自动提升，JWT 原主 AOF 重启 | 6813 | 6782 | 6860 | 有效 JWT 恢复 200，已退出登录的 JWT 保持 401，撤销键 TTL 保留 |
| 禁止自动提升，JWT 手动接管和轮换密钥 | 5016 | 9672 | 9719 | 提升后查证撤销键缺失。旧 JWT 均为 401，新 JWT 访问、退出登录和再次访问验证通过 |

**公开读。** 槽 15723 从 7603 转到 7604。活动 1803 和热点活动 1807 在强杀后约 407 毫秒均回源并返回新值。日志记录了 Lettuce 的 `PERSISTENT_RECONNECTS` 自适应刷新。

普通详情新旧版本键同时存在，查询使用 MySQL 当前版本。旧快照在客户端恢复时已过期。写入新快照后再次命中时，详情 SQL 为零。分类失效、回填后再次命中，分类 SQL 也为零。

**普通候补。** 场次 4 的取消事务提交后，订单为 `CANCELLED`，余量从 0 变 1，B 仍为 `WAITING`，名额事件为 `READY/PENDING`。槽 7184 从 7606 转到 7602。名额事件 `1bfcfd9c-d6ad-4120-aab2-321573572d31` 最终为 `CONFIRMED/DONE`，B 为 `SUCCESS`，转正订单、名额事件、转正通知事件和站内通知各一条，余量回到 0。重复取消返回 409。同一事件重投收到 ACK，数据库行数与余量保持一致。

**热点预约。** 槽 5649 从 7402 转到 7404。接管时 Redis 五键齐全，`READY`、代次 1、余量 3，A 的结算记录缺失。MySQL 余量为 2，A 已落库且 `redis_synced=TRUE`。一次维护未触发缺键恢复。

封写后通过管理员接口暂停。B 在偏移 1 完成，屏障在偏移 2，场次进入 `PAUSED`。A 按原号返回原订单，C 按原号查到 `UNKNOWN`。

恢复至代次 2 时 Redis 余量为 1。C 原号重试成功，超额请求被拒绝。MySQL 最终为 3 条有效订单、3 条命令结果、余量 0。 [热点故障用例](../../../src/test/java/com/localhub/hotreservation/HotReservationIT.java)

**JWT 撤销。** 原主掉线后，槽 7184 的从节点保持 `slave`，集群为 `fail`。两枚 JWT 都得到 503，无 Bearer 的分类返回 200。分支 A 使用原主完整 AOF 重启，撤销键 TTL 由 959420 毫秒降至 952440 毫秒。

分支 B 停旧应用后手动提升，确认副本仍有 `ready` 但缺撤销键。随后清除旧标记并启动使用新密钥的实例。隔离探针验证旧 JWT 均为 401。用新 JWT 访问在重建标记前为 503，重建后为 200，退出登录后为 401。 [JWT 恢复规则](../../../README.md)

本地实测覆盖单主进程强杀、落后副本接管和业务恢复。跨主机网络分区留待实际部署拓扑验证。 [部署待办](../../backlog.md)
