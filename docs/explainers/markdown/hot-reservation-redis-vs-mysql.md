---
title: 热点预约的 Redis 与两张 MySQL 表
template: doc
lang: zh
---

Redis 保存当前一轮的准入状态和申请处理中的数据。MySQL 的 `hot_session_control` 管场次与消费进度，`hot_command_result` 管每笔已处理的命令结果。正式名额和预约记录由原有业务表保存。

## A Redis 五个键分别保存什么

| Redis 键 | 内容 | 对应的 MySQL 数据 |
| --- | --- | --- |
| `state` | `phase`、`generation`、余量和候补快照、临时预占数、预约时间、快照位置 | 阶段和代次关联控制表。容量和时间来自业务表，余量也可由命令结果同步 |
| `requests` | `cmd:R1` 原命令、`accepted:R1` 发布确认、`done:R1` 已结算、`publish-retry:R1` 补发计数 | 结果表按场次和申请号保存终态。相同申请号串联两边 |
| `users` | 用户 ID 到在途预约或入候补申请号的映射 | 结果表有 `user_id`。在途索引在 Redis 中建立和删除 |
| `publish-pending` | 尚待发布确认或清理的申请号。补发领取后更新分数为下次可领取时间 | 结果已落库时，结算也可移除此记录 |
| `inflight` | 尚未在 Redis 结算的申请号。按原登记时间评分 | 结果落库后，后台通过 `redis_synced` 跟进缓存结算 |

## B 两张表分别保存什么

| MySQL 表 | 一行表示什么 | 关键字段 |
| --- | --- | --- |
| `hot_session_control` | 一个场次的控制记录 | `phase`、`generation`、`consumer_fence`、`processed_offset`、屏障的 ID 与最早发送时间 |
| `hot_command_result` | 某场次下一笔已经处理的命令 | 申请号、用户、类型、目标 ID、代次、日志位置、终态、业务 ID 或原因、处理后余量和候补人数、同步标记 |

## C 同一个 R1 在三处怎样变化

假设场次 `5371` 有 2 个名额，用户 `42` 提交直接预约 `R1`。以下是假设先收到发布确认，再完成消费的顺序。

| 时点 | Redis | 控制表 | 结果表 |
| --- | --- | --- | --- |
| 首次准入 | `pendingCount=1`，登记命令、用户索引和两个集合成员 | 本次准入没有更新控制行 | 没有 R1 |
| 写入发布确认 | `accepted:R1=1`，从 `publish-pending` 移除 R1 | 仍由消费者推进位置 | 此时可以仍没有 R1 |
| 消费成功并提交 | 结算前仍可见旧的余量和预占数 | `processed_offset` 推进到 R1 的日志位置 | `SUCCEEDED`、业务 ID、余量 1、`redis_synced=false` |
| 完成 Redis 结算 | `dbRemaining=1`，`pendingCount=0`，移除 R1 的在途记录 | 结算不推进消费位置 | 后台把 `redis_synced` 标为 `true` |
| 消费业务失败的另一种结果 | 同样会结算并释放这笔临时预占 | 也会推进消费位置 | 写 `FAILED` 和原因。假设没有其他操作，余量仍为 2 |

## D 暂停、迟到的结果与重建

| 场景 | 两边怎样配合 |
| --- | --- |
| 管理员暂停 | Redis 先把 `phase` 改成 `PAUSED`。MySQL 可以还在 `DRAINING`，记录本轮屏障信息 |
| 主动排空 | 当前版本在发屏障前检查本代次的待发布数量。完整队列仍有成员时继续等待 |
| 屏障处理完成 | 消费者更新控制表状态和位置，屏障分支直接返回 |
| 较旧结果晚到 | Redis 可以释放这笔申请的预占。较旧的日志位置不能覆盖较新的余量快照 |
| Redis 重建 | 初始化从业务表加载实际余量、候补人数和时间，再带上控制表的代次和消费位置。已落库结果仍可查询 |

成功预约的正式订单在 `reservation_order`。实际余量在 `activity_session`。实际候补记录在 `waitlist_entry`。`hot_command_result.business_id` 用于关联相应业务记录。
