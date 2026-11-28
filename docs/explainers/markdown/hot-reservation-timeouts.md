---
title: 热点预约的时间限制与超时处理
template: doc
lang: zh
---

等待发布确认、命令入队期限和屏障最早发送时间，约束的是三个不同环节。确认等待结束时，申请可能继续处理。命令入队太晚时，消费者会写失败结果。屏障时间到达后，维护任务才可以尝试发屏障。

## A 先看一笔申请用到的时间

| 时间 | 谁读取或生成 | 代码怎样使用 |
| --- | --- | --- |
| `bookingStart`、`bookingEnd`、`startTime` | 预热从场次同步到 Redis | 新请求须在预约窗口内且早于场次开始 |
| `admittedAt` | Redis `TIME` | 记录命令首次登记的毫秒时间 |
| `publishBefore` | `admittedAt + publishWindowMs` | 消费端用它检查 Stream 存储时间，配置为 5 秒窗口 |
| `confirmTimeoutMs` | Java 配置 | 等发布确认的时限，配置为 2 秒 |
| `storedAt` | 消费回调的 Stream 消息块时间 | 对比命令入队期限和屏障时间 |
| `barrierAfter` | 正常暂停时，由应用时钟计算 | 当前时间加发布窗口再加 1 秒，作为屏障最早发送时间 |

## B 等了 2 秒还没拿到确认

```java src=src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java lines=195-221
```

`publish()` 会等待确认回调，生产者的入队等待和确认参数也使用同一配置。接口收到 `false` 时返回 `UNKNOWN`，HTTP 状态是 `503`。发布消息或确认回调可能已经在途中。

用户先用原申请号查询。需要重试时用同一个申请号，Lua 会沿用已登记的原命令。后台也会扫描待发布集合补发。预占由结算处理，确认超时时不会直接退回。

## C 入队超过发布期限，或者消费已经晚于场次开始

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=130-161
```

假设 Redis 在 `10:00:00.000` 登记申请，入队截止为 `10:00:05.000`。Stream 时间为 `10:00:03.000` 时，通过发布期限检查。消费者即便稍后才读到它，仍继续检查业务时段和场次状态。

Stream 时间为 `10:00:05.100` 时，消费者记录 `FAILED`。这个检查在消费时发生。如果命令还没进入 Stream，时间到达本身不会生成 MySQL 结果。

`250 ms` 容差只用于 Stream 时间早于 Redis 登记时间的方向。它不延长发布期限。消费者还用数据库里的预约窗口复查 `admittedAt`，并要求处理时场次尚未开始。

## D 屏障到了最早发送时间

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=433-465
```

达到 `barrierAfter` 后，维护任务还要检查当前代次的待发集合。集合完整且已空时尝试发布屏障。消费端校验屏障 ID 和 Stream 时间，排在屏障前的消息失败时留在当前消息重试。

屏障过早会推进对应的日志位置，但不会转换排空状态。后续维护会在排空中继续尝试。发布迟迟未成功或消费一直卡住时，代码没有按时间强制结束排空。

## E 出现问题时先看哪个信号

| 现象 | 用户或运维怎样判断 |
| --- | --- |
| 提交返回 `CLOSED` | 查看预约窗口和场次时间，等待窗口开放或处理已截止的情况 |
| 接口返回 `UNKNOWN` | 查询原申请号，必要时用同号重试 |
| 结果已是 `FAILED` | 读 `reason`，先确认是发布时间、业务时间还是场次状态导致 |
| 排空状态久未变化 | 对照 `barrierAfter` 和 Stream 消费位置，区分屏障未发布和前方消息未处理 |

维护采用固定延迟，默认在上一轮完成后等 150 毫秒。补发没得到确认时，按 250 毫秒到 4 秒退避。消费遇到可重试异常时，约 1 秒后重试当前消息。[热点预约发布重试](../markdown/hot-reservation-publish-retry.md)

场次开始加发布窗口用于正常自动排空分支。场次结束后七天用于日志和缓存退役。这两个时间都由维护任务在满足状态条件时处理。
