---
title: 热点预约补发、排空与饥饿保护
lang: zh
template: doc
---

## A 管理员暂停时，还有一笔申请待发

管理员发起暂停后，Redis 关闭新申请，MySQL 记录 `DRAINING`、屏障 ID 和最早发送时间 `barrierAfter`。假设申请 A 发出后迟迟没有收到确认。维护先同步已落库结果。如果 A 已有结果，结算脚本会移除它。若没有结果，A 继续留在待发集合，由后续维护补发。[生命周期 Service](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L277) · [结算脚本](../../../src/main/resources/lua/hot-reservation-settle.lua)

时间达到 `barrierAfter` 后，维护读取当前代次的整个待发集合。只要还有申请，场次就继续排空。Broker 确认发布，或已有结果成功结算，都会把对应申请移出集合。待发数归零后发送屏障，消费者处理到屏障后才切到 `PAUSED` 或进入停用流程。恢复及旧版本遗留的停用状态也会复查是否有待发记录。[屏障判断](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L420)

Redis 连接暂时异常时，维护等待下一轮复查。Redis 待发资料确已丢失时，以持久日志为依据排空。此时只能恢复已经写入日志的申请。管理查询会用空值表示待发数量无法确认。

多实例部署时，各维护实例都需要使用新版本，排空保证才能覆盖所有发布方。旧版本实例仍可能在待发集合有记录时提前发屏障。

## B A 怎么让出重试机会

同一个 Redis 有序集合保存申请号和下次可补发时间。新登记仍以登记时间作为初始分数。维护执行 Lua 时，按 Redis 时间领取一条已到期的申请，并立即把分数改到将来。其他实例随后执行同一脚本，可以领取另一笔申请。Lua 使用同场次的 Redis 键，消费端继续按 Stream 的实际追加顺序办理业务。[补发领取脚本](../../../src/main/resources/lua/hot-reservation-claim-publish-retry.lua)

| 控制点 | 默认行为 |
| --- | --- |
| 单实例每场次的每轮补发 | 最多启动 8 次，耗时达到 500 ms 后停止启动新尝试 |
| 已经开始的发布 | 由客户端入队超时和等待发布确认的超时收尾。两处默认均为 2 秒 |
| 维护轮次间隔 | 上一轮结束后等 150 ms |
| 当前发布仍在执行，或实例未能写回 | 从领取起默认保留 4.25 秒。到期后其他实例可领取 |
| 发布返回未确认 | 从返回时开始计算 250 ms 到 4 秒的指数退避。Lua 校验领取序号后更新分数 |
| 进入下一轮后 | 选择最早到期的申请。旧申请一旦进入退避，其他已到期申请可以继续 |

A 超时后保留原申请号、原登记时间和发送截止时间。恢复后，A 若首次入日志时已超过原截止时间，消费者写入失败终态。如果 A 早已有结果，消费端按申请号去重。500 ms 约束的是启动新发布的时机。已经启动的调用可能跨过这条线，场次仍按维护任务的顺序扫描。[补发预算](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L541) · [发送期限校验](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L117)

## C 管理员怎样看进度

管理员用 `GET /api/admin/hot-sessions/{sessionId}/publish-backlog` 查看 `phase`、`generation`、`pendingCount` 和 `oldestPendingAgeMs`。`pendingCount` 包含还在退避的申请。最老等待时间从 Redis 的原登记时间计算，补发后仍持续累计。待发数为 0 时，最老等待时间为空。待发队列无法读取时，数量和等待时间均为空。[管理接口](../../../src/main/java/com/localhub/hotreservation/controller/HotReservationController.java#L100) · [统计脚本](../../../src/main/resources/lua/hot-reservation-publish-queue.lua)

## D 隔离环境验证

128 笔申请的故障复测中，屏障发送时的待发数从 128 变为 0。屏障后首次出现的申请从 104 笔变为 0。24 笔已在期限内写入日志的预约成功，104 笔超期申请现在得到「申请未在发送时限内持久入队」的失败终态。

另用一笔待发申请验证，`DRAINING` 和模拟旧版本留下的 `PAUSED` 都拒绝恢复。等旧代次处理完再恢复后，原申请的失败终态仍可从 MySQL 查询。

前 100 笔持续拿不到确认时，后 5 笔仍能全部到达终态。首条补发模拟耗时 600 ms，该轮只启动一次补发，下一轮跳过仍在退避的申请。两个缓存实例同时领取，也分别拿到了不同的申请。迟到的旧领取无法改写新分数，也无法把已确认项加回队列。

运行 `python scripts/run-hot-reservation-tests.py --barrier-probe`，结果写入 `target/hot-reservation-barrier-probe-after.json`。故障注入作用于应用发布调用，实际消息使用三节点 RabbitMQ Stream。测试按配置的维护间隔推进轮次。[实验代码](../../../src/test/java/com/localhub/hotreservation/HotReservationIT.java#L615) · [排空修复前的记录](../markdown/hot-reservation-pause-barrier-probe.md)

## E 2026-11-18 调整间隔的对照结果

对照基线已包含上一轮的屏障与饥饿修复。本轮将维护固定延迟从 250 ms 改为 150 ms，并把已返回的发布失败改为从返回时间计算退避。两项调整一起测量。正常负载每轮使用 128 路并发提交 1,840 个请求，预热一轮后取三轮中位数。故障指标来自每个版本各一次注入实验。

| 正常流量 | 调整前 | 调整后 |
| --- | ---: | ---: |
| 1,840 个提交全部返回 | 503 ms | 499 ms |
| 预约提交 P95，含满额拒绝 | 55 ms | 59 ms |
| 已受理预约的受理 P95 | 59 ms | 61 ms |
| 1,040 条命令全部落库 | 6,454 ms | 6,541 ms |
| 1,040 条结果全部同步到 Redis | 7,179 ms | 6,912 ms |
| 从最后落库到 Redis 全部同步，逐轮作差后取中位数 | 655 ms | 439 ms |
| 单独预热场次并转正 16 人 | 991 ms | 1,162 ms |

| 故障注入 | 调整前 | 调整后 |
| --- | ---: | ---: |
| 单笔卡住，发布恢复到进入 `PAUSED` | 4,525 ms | 524 ms |
| 128 笔申请，发布恢复到最后一笔失败终态可查 | 4,969 ms | 3,999 ms |
| 前 100 笔持续未确认，尾部 5 笔全部查到终态 | 4,261 ms | 3,374 ms |
| 发屏障时待发数 / 屏障后首次入日志的申请数 | 0 / 0 | 0 / 0 |

主要收益在 Redis 同步尾部和故障恢复。落库与候补转正的中位耗时有上升。测试采用单应用实例，资源开销未测量。调参保留 2 秒确认、5 秒业务发送窗口和 500 ms 每轮补发启动预算。

`--retry-tuning baseline` 和 `--retry-tuning tuned` 分别标记产物，按运行时的代码和配置取值。输出文件前缀为 `target/hot-benchmark-retry-` 和 `target/hot-reservation-barrier-probe-retry-`。
