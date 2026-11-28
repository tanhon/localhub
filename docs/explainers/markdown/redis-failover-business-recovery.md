---
template: doc
theme: blueprint
lang: zh
title: Redis 副本接管后，LocalHub 怎么恢复业务和任务
subtitle: 普通预约、候补、通知、公开查询与热点预约
file: redis-failover-business-recovery
依据: 当前工作区源码与官方文档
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

受保护接口仍先经过认证，Redis 故障时可能返回 `503`。已经提交的后台任务可继续处理，前提是各自依赖的 MySQL、应用进程和 RabbitMQ 可用。当前本地脚本三主零副本，带副本接管属于独立验收。 `README.md:81` · `scripts/start-local-redis-cluster.ps1:57` · `docs/backlog.md:45`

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

`src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java:61-141` · `src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java:119-176` · `src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java:78-125` · `src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java:195-215`

现有维护任务会识别 Redis 缺键，进入排空后重建。**如果落后副本的五个键仍在且都能通过 `READY` 检查，当前代码可能继续受理。** 已标记 `redis_synced=TRUE` 的结果也不会被普通回写扫描重放。当前集成测试覆盖删键后的恢复。这种测试还需要扩展到键齐全、内容回退的副本接管。 `src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java:78-83` · `src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java:414-431` · `src/main/resources/mapper/HotReservationMapper.xml:87-99` · `src/test/java/com/localhub/hotreservation/HotReservationIT.java:338-372`

## E 建议恢复顺序与验收标准

1. **封住受影响热点场次的新命令。** 从获知故障起，在 Redis 之外对各应用实例停收这些命令。保留结果查询、维护任务和 Stream 消费。管理 `pause` 先写 Redis，故障时可能失败，外围入口需要能独立关闭。 `src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java:264-293`
2. **接管后继续处理旧代申请。** 观察 Redis 角色与槽覆盖，再核对热点场次的 MySQL `phase`、`generation`、`processed_offset`，以及 Stream 和待发统计。Redis 恢复后用管理员 `pause` 启动排空，已经进入恢复排空的场次观察其进度。屏障是写入同一日志的标记，消费到屏障说明此前的日志已经处理。待发统计不可读，或者回退后显示为零，都无法证明所有 `UNKNOWN` 曾写入日志。 `README.md:213-215` · `src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java:444-465` · `src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java:565-568`
3. **重建并逐项开放。** 旧代排空完成后，现有恢复流程按新代次用 MySQL 余量、候补数和消费位置初始化 Redis。确认旧申请结果能查、原号重试不重复扣名额、候补顺序正确，再开放热点写。普通候补扫描会跳过热点场次，故障期间继续保留场次隔离。 `src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java:228-254` · `src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java:299-318` · `src/main/java/com/localhub/waitlist/service/impl/WaitlistAllocationServiceImpl.java:83`
4. **验收业务数据。** 隔离集群里验证一笔取消只释放一次、B 只转正一次、通知只产生一条。用键齐全但热点状态落后的副本接管。检查已确认命令能出终态，已落库命令不重做，`UNKNOWN` 能用原号追踪。分开记录槽位恢复、任务清空和热点重新开放的时间。 `docs/backlog.md:45`

长期数据保护以 **MySQL 备份与恢复演练**和 **RabbitMQ Stream 实际副本、持久存储及日志保留**为重点。Stream 保留窗口须覆盖故障处理加积压消费。当前协议允许用户携原号重试 `UNKNOWN`。将来若要求这类仅在 Redis 预占过的申请也能由后台自动捞回，应在对外承诺前持久化完整命令，再由后台补发。 [RabbitMQ Streams 数据安全与保留](https://www.rabbitmq.com/docs/streams) · `README.md:202-217`
