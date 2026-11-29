---
title: 热点预约源码导读
template: doc
lang: zh
style: off
---

热点预约把受理、落库和结算分成三步。Redis 预占额度，RabbitMQ Stream 持久保存申请，MySQL 提交订单、候补、Outbox 和申请终态。维护任务再把结果同步回 Redis。

## A 目录和职责

```tree
hotreservation/
  controller/ | 用户提交查询与管理端热点操作
    HotReservationController
    AdminHotSessionController
  service/ | 对外服务接口
    HotReservationService
    HotSessionLifecycleService
    HotSessionMaintenanceService
    HotSessionDiagnosticsService
    HotSessionStateCache
    HotAdmissionCache
    HotPublishQueueCache
    HotReservationProcessor
    impl/ | 服务实现与包内协作者
      HotReservationServiceImpl
      HotSessionLifecycleServiceImpl
      HotSessionMaintenanceServiceImpl
      HotSessionDiagnosticsServiceImpl
      HotSessionStateCacheImpl
      HotAdmissionCacheImpl
      HotPublishQueueCacheImpl
      HotRedisSupport
      HotReservationProcessorImpl
      HotSessionResources
      HotSessionLockSupport
      HotCommandExecutor
  messaging/ | Stream 客户端与消费回调
    HotCommandLog
    RabbitHotCommandLog
    HotCommandCodec
    HotStreamConsumerLoop
    HotStreamDiagnostics
  domain/ | 命令、终态、阶段、控制行和旧消费者失效异常
  dto/ | HTTP 请求与响应
  mapper/ | 热点控制行和结果表
  job/ | 预热和维护调度
  config/ | localhub.hot-reservation 配置
```

| 服务接口与实现 | 负责什么 |
| --- | --- |
| `HotReservationService` → `HotReservationServiceImpl` | 校验请求绑定，查 MySQL 终态，调用 Redis 原子准入并尝试发布。查询优先读取本人持久结果。 |
| `HotSessionStateCache` → `HotSessionStateCacheImpl` | 初始化与清理场次状态、结算余量快照，并按 Redis 时钟领取全实例共享的每秒维护执行权。 |
| `HotAdmissionCache` → `HotAdmissionCacheImpl` | 原子登记用户申请、预占和进入待发队列，也读取原命令和确认标记。 |
| `HotPublishQueueCache` → `HotPublishQueueCacheImpl` | 处理发布确认、发送独占期领取、失败延后重试和积压统计。收到确认后移出待发记录，结算时释放预占。 |
| `HotRedisSupport` | 提供五个同槽键的固定顺序、Lua 加载和发送独占期时长计算。 |
| `RabbitHotCommandLog`、`HotCommandCodec` | 管理场次日志和客户端，编码原有消息属性与 JSON，等待 Broker 确认。 |
| `HotStreamConsumerLoop` | 每次订阅维护自己的进度。按数据库位置接管，当前消息失败时原地重试，遇到失效的消费者授权编号时停止回调。 |
| `HotReservationProcessor` → `HotReservationProcessorImpl` | 锁定场次与消费进度，在保存点内调用包内的 `HotCommandExecutor`。结果和 offset 随事务一起提交。 |
| `HotSessionLifecycleService` → `HotSessionLifecycleServiceImpl` | 管理名单，发起预热、暂停和恢复。恢复时先提交新代次，再读快照初始化缓存。 |
| `HotSessionMaintenanceService` → `HotSessionMaintenanceServiceImpl` | 按轮结算 Redis、补发待发申请和发送控制命令。推进移除和退役时，调用生命周期实现的包内方法。 |
| `HotSessionResources`、`HotSessionLockSupport` | 统一管理侧活动 → 场次锁顺序。锁内注销旧客户端，锁外关闭旧客户端和删除退役资源。 |
| `HotSessionDiagnosticsService` → `HotSessionDiagnosticsServiceImpl` | 读控制行，聚合 Redis 待发、Stream 进度、MySQL 待同步和单笔申请阶段。 |

## B 五条调用链

图中的服务接口是 Controller 和 Job 的调用入口。沿调用链阅读时，从接口进入上表对应的实现类。

```flow
用户提交与查询 -> HotReservationController -> HotReservationService
HotReservationService -> HotAdmissionCache -> Redis: 登记和预占
HotReservationService -> RabbitHotCommandLog: 发布
RabbitHotCommandLog -> HotStreamConsumerLoop -> HotReservationProcessorImpl -> HotCommandExecutor
管理员增删与启停 -> AdminHotSessionController -> HotSessionLifecycleService -> HotSessionResources
HotReservationWarmupJob -> HotSessionLifecycleService: 名单与预热
HotReservationWarmupJob -> HotSessionMaintenanceService: 结算、补发、阶段推进
管理员状态与积压 -> AdminHotSessionController -> HotSessionDiagnosticsService
HotSessionDiagnosticsService -> Redis & Stream & MySQL
```

假设场次 `5371` 处于 `READY`，还有 100 个名额。用户提交预约后，Redis 把预占增加到 1，MySQL 余量仍为 100。Broker 确认持久入队后，HTTP 返回 `202 ACCEPTED`。确认超时时返回 `503 UNKNOWN`，客户端保留原申请号。再次提交若读到 `SETTLED`，服务用原申请号二次查询 MySQL。

消费者从 `processedOffset + 1` 继续，依次取得活动共享锁、场次排他锁和控制行锁。成功时写订单、Outbox 和结果，同时推进 offset。业务拒绝回滚到保存点并写 `FAILED`，系统故障整笔回滚并重试同一条。旧消费者持有的 `consumerFence` 失效后，无法再推进日志。

MySQL 终态可查询时，Redis 可能仍在等结算。维护按结果的代次和日志位置同步余量，只在移除未结算项时释放预占。诊断会显示从 `PUBLISH_UNCONFIRMED`、`STREAM_PENDING`、`REDIS_SYNC_PENDING` 到 `COMPLETED` 的进度。当前处理中的消息只显示当前消费者授权编号下、还没提交的位置。

三个缓存接口使用同一组场次键。准入先按申请号登记，待发队列用相同的发送独占期规则处理确认和补发，场次状态最后按消费结果结算。用于 Lua 的键顺序集中在 `HotRedisSupport.keys()`。

## C 十二个阶段

```state LR
[*] -> PENDING: 管理员登记
[*] -> INITIALIZING: 配置场次直接预热
[*] -> DISABLED: 移除尚未登记的配置场次
PENDING -> INITIALIZING: 开始预热
PENDING -> DISABLED: 尚未预热即移除
INITIALIZING -> READY: 接入日志并初始化
INITIALIZING -> PAUSED: 活动或场次状态变化
INITIALIZING -> REMOVAL_DRAINING: 移除
READY -> DRAINING: 正常暂停
READY -> RECOVERY_DRAINING: Redis 状态缺失
READY -> REMOVAL_DRAINING: 移除
DRAINING -> PAUSED: 消费有效屏障
RECOVERY_DRAINING -> RECOVERED: 消费有效屏障
REMOVAL_DRAINING -> DISABLING: 消费有效屏障
DRAINING -> REMOVAL_DRAINING: 排空时改为移除
RECOVERY_DRAINING -> REMOVAL_DRAINING: 恢复排空时改为移除
PAUSED -> INITIALIZING: 恢复并推进代次
RECOVERED -> INITIALIZING: 恢复并推进代次
PAUSED -> DISABLING: 移除已暂停场次
RECOVERED -> DISABLING: 移除已恢复排空场次
DISABLING -> REMOVAL_DRAINING: 复查发现仍有待发项
DISABLING -> DISABLED: 清理 Redis
DISABLED -> PENDING: 重新登记并推进代次
PAUSED -> RETIRING: 结束超七天且已排空
DISABLED -> RETIRING: 结束超七天
RETIRING -> RETIRED: 清理 Stream、Redis 并写回
```

`READY` 才允许新登记。三个排空阶段仍允许处理原申请，`DISABLING` 允许已接管的消费者推进日志，禁止重新接入。`generation` 标识准入代次，`consumerFence` 标识当前被授权消费者的编号，`processedOffset` 记录 MySQL 已提交的消费位置。

暂停先关闭 Redis 新登记，再登记屏障 ID 和最早发送时间。维护每轮每场次最多开始 8 次补发，超过 500 ms 后停止启动新尝试。待发检查通过后，维护将 `BARRIER` 发到同一条 Stream。消费者核对屏障 ID 与消息块时间，然后按控制行当前的阶段推进。

退役在事务内复查 `RETIRING`，随后在锁外删除 Stream 和 Redis，最后重新加锁提交 `RETIRED`。清理中断时，下轮从持久化的 `RETIRING` 继续。

## D 顺着代码读

1. 从 `HotReservationServiceImpl.submit()` 经准入缓存跟一笔申请进入 Lua，再看待发队列怎样记录确认。 [用户端 Controller](../../../src/main/java/com/localhub/hotreservation/controller/HotReservationController.java) · [申请服务实现](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java) · [准入缓存](../../../src/main/java/com/localhub/hotreservation/service/impl/HotAdmissionCacheImpl.java) · [准入 Lua](../../../src/main/resources/lua/hot-reservation-admit.lua) · [待发队列缓存](../../../src/main/java/com/localhub/hotreservation/service/impl/HotPublishQueueCacheImpl.java)
2. 从日志回调进入消费事务，再去 `HotCommandExecutor` 看建单、候补转正和 Outbox。 [消费回调](../../../src/main/java/com/localhub/hotreservation/messaging/HotStreamConsumerLoop.java) · [消费事务](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java) · [业务执行](../../../src/main/java/com/localhub/hotreservation/service/impl/HotCommandExecutor.java)
3. 从管理端的 `pause()` 跟到维护发送屏障，再看消费者修改阶段。场次状态缓存负责预热、关闭准入和结果结算。 [管理端 Controller](../../../src/main/java/com/localhub/hotreservation/controller/AdminHotSessionController.java) · [生命周期实现](../../../src/main/java/com/localhub/hotreservation/service/impl/HotSessionLifecycleServiceImpl.java) · [场次状态缓存](../../../src/main/java/com/localhub/hotreservation/service/impl/HotSessionStateCacheImpl.java) · [维护实现](../../../src/main/java/com/localhub/hotreservation/service/impl/HotSessionMaintenanceServiceImpl.java) · [积压诊断实现](../../../src/main/java/com/localhub/hotreservation/service/impl/HotSessionDiagnosticsServiceImpl.java)
4. 对照控制表和结果表，再看测试如何复现 Redis 缺失、发布故障及第二实例接管。 [Mapper XML](../../../src/main/resources/mapper/HotReservationMapper.xml) · [两张表字段说明](../html/hot-reservation-database-tables.html) · [发送和接管详解](../html/hotspot-warmup-walkthrough.html#panel-G)

## E 相关测试

| 测试 | 阅读重点 |
| --- | --- |
| `HotReservationControllerTest` | 九个路由、鉴权、状态码及阶段 JSON。 |
| [HotReservationServiceImplTest](../../../src/test/java/com/localhub/hotreservation/service/impl/HotReservationServiceImplTest.java) | 确认不明、原申请重试、`SETTLED` 二次查证与代次变化。 |
| [HotSessionMaintenanceServiceImplTest](../../../src/test/java/com/localhub/hotreservation/service/impl/HotSessionMaintenanceServiceImplTest.java) | 退役和断开连接的锁内外顺序、旧客户端关闭和每秒维护限流。 |
| `HotReservationProcessorImplTest`、`HotStreamConsumerLoopTest` | 消费接管、坏消息、事务失败和 offset。 |
| `HotSessionPhaseTest` | 十二个阶段的分组判断。 |
| [HotRedisCacheTest](../../../src/test/java/com/localhub/hotreservation/service/impl/HotRedisCacheTest.java) | 准入传参、共用发送独占期、尝试次数与待发统计解析。 |
| `HotReservationIT` | 从 `admissionAndProjection_shouldNotDoubleDeductOrResetAcrossInstances()` 开始，接着看诊断、Redis 恢复与多实例清理。 |

[测试目录](../../../src/test/java/com/localhub/hotreservation) · [集成测试入口](../../../scripts/run-hot-reservation-tests.py) · [基线准备脚本](../../../scripts/prepare-hot-reservation-baseline.py) · [RabbitMQ 测试配置](../../../scripts/hot-reservation-test/)
