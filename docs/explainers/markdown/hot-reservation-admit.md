---
title: 热点预约怎样通过 Redis 准入
template: doc
lang: zh
---

`admit()` 在 Redis 中登记一笔命令。直接预约还会临时预占一个名额。Java 拿回命令后尝试发布到 RabbitMQ Stream，消费者再写入正式业务结果。

## A 从一笔预约开始

假设场次 `5371` 可以预约，用户 `42` 提交一条 `RESERVE` 命令。下文用 `R1` 代指这笔申请的 UUID。此时 Redis 的 `dbRemaining=2`、`pendingCount=1`、`waiting=0`，还有一个可临时预占的名额。

```flow LR
用户提交 -> submit
submit -> Redis admit: 读 MySQL 结果与场次状态后
Redis admit -> submit 收到 HotCommand: 登记并临时预占
submit 收到 HotCommand -> RabbitMQ Stream: 尝试发布
RabbitMQ Stream -> 消费者写 MySQL
消费者写 MySQL -> Redis settle: 同步余量并结算预占
```

`submit()` 先校验命令类型和目标记录 ID。接着按场次 ID 和申请号查 MySQL。已有结果且参数一致时，接口直接返回结果。没有结果时，再根据场次状态决定是否进入 Redis 准入。

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java lines=51-89
```

## B Java 怎样把参数传给 Lua

`ADMIT` 加载 classpath 内的 `lua/hot-reservation-admit.lua`，声明脚本返回 `String`。`redis.execute()` 把 `keys(id)` 放进 Lua 的 `KEYS`，其余参数按顺序放进 `ARGV`。Lua 下标从 `1` 开始。

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java lines=103-127
```

五个键都带有同一个 `{5371}` 标签，因此 Redis Cluster 会把它们路由到同一个槽。下面省略前缀 `localhub:reservation:{5371}:`。

| Lua 下标 | Redis 键 | 脚本用它做什么 |
| --- | --- | --- |
| `KEYS[1]` | `state` | 读场次状态、时间、代次及容量，登记临时预占 |
| `KEYS[2]` | `requests` | 根据申请号查旧命令、保存新命令 |
| `KEYS[3]` | `users` | 检查和登记用户尚未结算的预约或入候补申请 |
| `KEYS[4]` | `publish-pending` | 登记还需追踪发布确认的申请号 |
| `KEYS[5]` | `inflight` | 登记尚未结算的申请号，供准入检查总量 |

| Lua 下标 | Java 传入内容 | 本例 |
| --- | --- | --- |
| `ARGV[1]` | `request.requestId()` | `R1` 代表真实 UUID |
| `ARGV[2]` | 用户 ID 转成字符串 | `"42"` |
| `ARGV[3]` | `request.type().name()` | `"RESERVE"` |
| `ARGV[4]` | 目标记录 ID 字符串，未提供时传空字符串 | `""` |
| `ARGV[5]` | 场次 ID 转成字符串 | `"5371"` |
| `ARGV[6]` | 配置的发布窗口，单位毫秒 | `"5000"` |
| `ARGV[7]` | 配置的单场次在途请求上限 | `"5000"` |
| `ARGV[8]` | MySQL 查询结果是否允许登记新命令 | `"1"` |

`CANCEL_RESERVATION` 传预约记录 ID，`LEAVE_WAITLIST` 传候补记录 ID。`RESERVE` 和 `JOIN_WAITLIST` 都传空字符串。 [Redis Lua 参数文档](https://redis.io/docs/latest/develop/programmability/eval-intro/)

## C 为什么先找旧申请，再检查 READY

```lua src=src/main/resources/lua/hot-reservation-admit.lua lines=1-21
```

1. `#KEYS` 是键的数量。循环逐个执行 `EXISTS`，少一个键就返回 `UNAVAILABLE`。五键齐全是读取旧命令的前置条件。
2. `'cmd:' .. ARGV[1]` 拼出 Hash 字段名 `cmd:R1`。`HGET` 找到时，脚本直接返回保存的 JSON，在这里结束。原来的时间、代次、预占和排序分数都沿用。
3. 申请号首次出现时，`ARGV[8]` 必须为 `"1"`，Redis `phase` 也必须是 `READY`。任何一处关闭都拒绝新申请。
4. 脚本用 Redis `TIME` 算出毫秒时间戳。`now` 可以等于 `bookingStart`，必须早于 `bookingEnd` 和 `startTime`。
5. `ZCARD` 统计 `inflight` 成员数。减去 `_` 后达到 `maxPending`，返回 `BUSY`。

排空期间，`submit()` 允许请求进入 Lua，但传 `allowNew=false`。`R1` 若已登记，仍可以取出原命令。另一个新的申请号会被拒绝。

如果 Java 刚读到 MySQL 为 `READY`，暂停又先把 Redis 的 `phase` 改为 `PAUSED`，Lua 同样拒绝新申请。如果 Lua 先执行完，这笔已经登记的申请会进入后续排空流程。

## D 哪些命令会临时占名额

```lua src=src/main/resources/lua/hot-reservation-admit.lua lines=23-31
```

| 命令 | 检查该用户是否已有在途预约或入候补 | 检查候补人数与余量 | 增加 `pendingCount` |
| --- | --- | --- | --- |
| `RESERVE` | 是 | 是 | 是 |
| `JOIN_WAITLIST` | 是 | 跳过 | 跳过 |
| `CANCEL_RESERVATION` | 跳过 | 跳过 | 跳过 |
| `LEAVE_WAITLIST` | 跳过 | 跳过 | 跳过 |

`HEXISTS users 42` 检查 Hash 里有没有用户 `42` 这个字段。有就返回 `USER_PENDING`。同一申请号的重试在此之前已经返回，走到这里的是新申请号。

对 `RESERVE`，先看 `waiting`。如果有人在候补，返回 `WAITLIST_FIRST`。否则比较 `dbRemaining` 和 `pendingCount`。

本例还有 `2 - 1 = 1` 个可预占名额。`HINCRBY` 把 `pendingCount` 从 `1` 加到 `2`，Redis 中的 `dbRemaining` 仍为 `2`。紧接着另一个用户提交新预约时，看到 `2 <= 2`，得到 `FULL`。

Redis 在同一节点上执行完整段 Lua 后才执行其他客户端命令。因此，两个请求不会同时读到 `pendingCount=1` 后各占一个名额。 [Redis Lua 原子执行说明](https://redis.io/docs/latest/develop/programmability/eval-intro/)

## E 准入通过后，五个键变成什么样

```lua src=src/main/resources/lua/hot-reservation-admit.lua lines=33-45
```

`cjson.encode` 把 Lua 表编码成 JSON。`ARGV[4] ~= '' and ARGV[4] or cjson.null` 表示有目标时取其 ID，否则写入 JSON `null`。用户和业务记录 ID 等字段以字符串传递，避免 Redis Lua 的浮点数表示丢失大整数 ID 的精度。

`generation` 从 `state` 读取，供消费者校验命令属于哪一轮运行。`admittedAt=now` 是登记时间。`publishBefore=now+发布窗口` 是消费者判断消息有没有及时持久入队的上限。5 秒是这里配置的窗口，脚本写入时间戳，后续由发布和结算流程维护记录。

| 键 | 本例变动 |
| --- | --- |
| `state` | `pendingCount` 从 `1` 变为 `2` |
| `requests` | `cmd:R1` 存入完整命令 JSON |
| `users` | `42` 指向 `R1` |
| `publish-pending` | 加入成员 `R1`，分数为 `now` |
| `inflight` | 加入成员 `R1`，分数为 `now` |

发布确认后，`markAccepted()` 标记已确认并移除 `publish-pending` 中的成员。结算时，`settle` 移除 `inflight` 中的成员。直接预约还会释放对应的临时预占计数，并按结果同步 Redis 余量。

## F Java 收到 Lua 的返回值之后

Lua 返回 JSON 时，`admit()` 以 `{` 开头识别 JSON，再用 `json.readValue` 转成 `HotCommand`。新登记和申请号重试返回同样结构的命令。

| Lua 返回值 | 触发条件 | Java 对应错误码 |
| --- | --- | --- |
| `UNAVAILABLE` | 键缺失，或新申请未通过场次状态检查 | `SERVICE_UNAVAILABLE` |
| `BUSY` | 场次中的在途申请达到上限 | `SERVICE_UNAVAILABLE` |
| `CLOSED` | 提交时间超出准入时段 | `CONFLICT` |
| `USER_PENDING` | 用户已有未结算的预约或入候补申请 | `CONFLICT` |
| `WAITLIST_FIRST` | 存在候补人员，直接预约要让给候补 | `CONFLICT` |
| `FULL` | Redis 余量已被临时预占用完 | `CONFLICT` |

`submit()` 拿到命令后再核对用户、命令类型和目标 ID。相同申请号带着不同参数重试，会在这里得到冲突。若发布已有确认或本次确认成功，接口返回 `ACCEPTED`。发布结果待确认时返回 `UNKNOWN`，可以保留原申请号重试。

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java lines=84-112
```

消费者随后检查代次、Stream 存储时间和数据库业务条件。预约是否成功，要看消费者写入的业务结果。可从 `HotReservationProcessorImpl.process()` 的代次检查继续读。

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=125-155
```
