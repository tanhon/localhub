---
title: 热点预约的预热、预占与候补分配
lang: zh
template: doc
---

## A 场次 5371 从 100 个名额开始

`HotReservationWarmupJob` 启动后检查配置名单，之后定期补查。`warmup` 读取场次状态、预约时间、数据库余量和候补人数，再初始化同一 Redis Cluster 槽内的状态。MySQL 控制行和 Lua 代次共同约束初始化。两个应用都来预热，后一份相同代次的初始化会被跳过。程序重启也不会把已预占的额度重置为 100。

[预热 Job](../../../src/main/java/com/localhub/hotreservation/job/HotReservationWarmupJob.java) · [生命周期 Service](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java)

## B A 的申请何时算已受理

A 使用 UUID 提交 `RESERVE`。服务先按场次和申请号检查持久结果，再用 Lua 检查预约时间、候补、重复申请和可继续受理额度。同一次 Lua 执行还会登记待发送申请。此时 `dbRemaining` 是 100，`pendingCount` 是 1，可继续受理 99 笔。

```sequence num
用户 A -> 预约入口: 提交 RESERVE 和申请号
预约入口 -> Redis Lua: 检查并临时预占
预约入口 -> RabbitMQ Stream: 追加持久申请
RabbitMQ Stream --> 预约入口: 确认保存
预约入口 --> 用户 A: HTTP 202 与申请号
消费者 -> MySQL: 扣名额、建单、保存结果和位置
用户 A -> 预约入口: 查询本人申请
预约入口 --> 用户 A: SUCCEEDED 和订单号
```

消费者在一个事务中提交订单、余量、结果、通知 Outbox 和日志位置。MySQL 提交后，余量变成 99。维护任务同步该结果，将 Redis 的余量快照改为 99，并结算 A 的预占，`pendingCount` 降到 0。旧结果仍可结算对应的预占，余量快照按版本保留最新值。

[受理 Service](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java) · [预占 Lua](../../../src/main/resources/lua/hot-reservation-admit.lua) · [结算 Lua](../../../src/main/resources/lua/hot-reservation-settle.lua)

## C 取消后由原候补队首接位

场次 5375 满员，已有 2,000 人候补。订单持有人提交 `CANCEL_RESERVATION` 后，取消命令进入该场次的日志。消费者在数据库事务中核对订单归属，取消订单，释放一个名额。接着按加入时间和 ID 选队首，将这个名额用于转正，并保存通知事件。提交后剩余名额仍为 0，候补人数变成 1,999。

直接预约、加入候补、退出候补和取消共用该场次的日志。A 的申请已持久写入，B 随后加入候补，消费者先处理 A。已有候补时，数据库资格校验会拒绝直接预约，旧同步入口和候补任务也会检查场次控制记录。

[命令处理与候补转正](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java)

## D 出错时从什么位置恢复

| 情况 | 处理方式 |
| --- | --- |
| 发布确认未返回 | 入口返回 `UNKNOWN` 并保留申请号。补发任务重用原登记时间和申请号 |
| 明确超过发送时限 | 消费者记录失败终态，再结算 Redis 预占 |
| MySQL 临时故障 | 消费者保留当前位置，重试当前申请。后面的命令等待 |
| 消费者退出 | 接管实例从 MySQL 位置继续读，旧实例的消费代次失效 |
| Redis 键丢失 | 暂停新申请，等日志处理到恢复屏障，再从数据库按新代次初始化 |

MySQL 事务提交前的临时失败会阻止后续命令推进。提交结果未知时，重读已提交的进度和申请号可避免重复扣名额。日志保留到场次排空、活动结束满 7 天之后，申请结果仍可在 MySQL 查询。

[RabbitMQ Stream Java 客户端](https://rabbitmq.github.io/rabbitmq-stream-java-client/stable/htmlsingle/) · [日志接入和接管](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java)

## E 接口与启用顺序

先运行数据库升级脚本并准备多节点集群，再打开 `localhub.hot-reservation.enabled`。预热进入 `READY` 后，用户通过 JWT 调用 `POST /api/hot-sessions/{sessionId}/commands`。每个新操作生成一个申请号，同一操作重试继续使用原号。

```json
{"requestId":"12345678-1234-1234-1234-123456789abc","type":"RESERVE"}
```

`JOIN_WAITLIST` 也只需申请号和类型。`LEAVE_WAITLIST` 的 `targetId` 是候补记录 ID，`CANCEL_RESERVATION` 的 `targetId` 是预约订单 ID。查询 `GET /api/hot-sessions/{sessionId}/commands/{requestId}`，查看是否成功以及关联记录。管理员修改容量、时间或状态前，先暂停相关热点场次并等待 `PAUSED`，修改后恢复预热。

[启用说明](../../../README.md) · [接口](../../../src/main/java/com/localhub/hotreservation/controller/HotReservationController.java) · [数据库升级](../../../src/main/resources/db/mysql/schema.sql)

## F 性能怎样比较

使用相同的 500 名用户、32 并发和 100 个可分配名额，对照同步预约与热点预约。分别记录入口调用耗时、正式订单全部完成的耗时，以及场次行锁等待的采样峰值。热点入口减少高峰期进入建单事务的请求，正式建单速度仍取决于同一场次的顺序消费。单轮结果用来观察本地差异，长期吞吐量需要重复测量。

| 本地单轮 Service 调用 | 原同步预约 | 热点异步预约 |
| --- | ---: | ---: |
| 500 次入口调用结束 | 1,023 ms | 132 ms |
| 入口 P95，包含额度拒绝 | 268 ms | 23 ms |
| 全部调用返回且已核对正式结果 | 1,023 ms | 1,174 ms |

两种路径均确认 100 笔。热点流程的场次行锁等待人数采样峰值为 0。另在三节点 RabbitMQ 上停止已确认消息所在 Stream 的主节点，订单仍在恢复后提交一次。两应用实例接管和 Redis 状态丢失重建也通过集成验证。

[集成验证](../../../src/test/java/com/localhub/hotreservation/HotReservationIT.java) · [一键验证脚本](../../../scripts/run-hot-reservation-tests.py)
