---
title: 热点预约 submit 方法详解
template: doc
lang: zh
---

`submit()` 接收用户命令。已有业务结果时，它直接返回结果。新命令先在 Redis 登记，再尝试发布到 RabbitMQ Stream。

## A 首次提交的路线

假设用户 `42` 预约场次 `5371`。用 `R1` 代指他提交的 UUID，命令类型是 `RESERVE`，目标记录 ID 为空。

```flow LR
Controller -> submit: 场次、用户、请求
submit -> MySQL: 查业务结果和场次状态
MySQL -> Redis: 无业务结果且允许进入准入
Redis -> RabbitMQ Stream: 取到命令且尚无发布确认标记
RabbitMQ Stream -> 消费者写业务结果
```

控制器从 URL 取场次 ID，从 JWT 的 `subject` 取用户 ID，从请求体取命令。`submit()` 的结果包含 `requestId`、`status`、`businessId` 和 `reason`。

```java src=src/main/java/com/localhub/hotreservation/controller/HotReservationController.java lines=52-72
```

## B 先检查命令是否符合入口规则

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java lines=35-58
```

方法先检查用户 ID 和热点入口开关。它要求小写 UUID 形状的申请号，并拒绝用户提交内部维护命令 `MAINTAIN` 和屏障命令 `BARRIER`。

`needsTarget != (request.targetId() != null)` 比较两件事。命令是否需要目标，以及请求是否给了目标。两者必须一致。实际给出的 ID 还必须大于 `0`。

| 命令 | `targetId` |
| --- | --- |
| `RESERVE` | 空，消费者将尝试创建预约 |
| `JOIN_WAITLIST` | 空，消费者将尝试创建候补 |
| `CANCEL_RESERVATION` | 要取消的预约记录 ID |
| `LEAVE_WAITLIST` | 要退出的候补记录 ID |

## C 优先查 MySQL 是否已经处理过

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java lines=60-81
```

`selectResult(5371, R1)` 按场次与申请号查 `hot_command_result`。如果找到结果，逐项核对用户、类型和目标 ID。`Objects.equals` 允许比较两个 `null`，也能比较实际的目标 ID。

参数一致就直接返回已存结果。替换其中任何一项都会得到 `CONFLICT`。这个分支早于场次状态检查，所以场次暂停或 Redis 重建后，已落库的结果仍可通过同一申请号返回。

如果结果不存在，再调用 `selectState`。`READY` 允许尝试登记新命令。三种排空状态允许进入 Lua 查旧命令。其他状态以及没有控制记录的场次会被拒绝。

## D Redis 登记或者找回原命令

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java lines=83-99
```

`cache.admit()` 找到旧申请时返回原命令。新申请要通过场次与容量检查。直接预约还会临时预占名额。排空时传入 `allowNew=false`，Lua 仍可返回已经登记的命令。

MySQL 暂无结果时，Redis 仍可能保存着 `R1`。所以取回命令后，Java 要再核对一次用户、类型和目标 ID。随后 `cache.accepted()` 查 `accepted:R1`。标记已存在就直接返回 `ACCEPTED`。

`admit()` 发生 Redis 访问异常时，`catch` 将它转成 `SERVICE_UNAVAILABLE`，提示保留原申请号。Lua 正常返回的业务拒绝由缓存方法转换为业务异常。

## E 发布确认怎样变成接口响应

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java lines=101-113
```

`commandLog.publish()` 选用该场次的生产者，调用 `send` 后等待确认回调。`true` 表示收到肯定确认。此时 `markAccepted()` 尝试写 `accepted:R1` 并移除待发布记录。

如果更新 Redis 标记时抛出 `DataAccessException`，接口仍返回 `ACCEPTED`，因为肯定确认已经收到。若发布返回 `false`，接口返回 `UNKNOWN`。例如等待确认超时时，消息仍可能已到达。

| 返回状态 | 用户能知道什么 | 控制器 HTTP 状态 |
| --- | --- | --- |
| `ACCEPTED` | 申请已有发布确认，业务结果可稍后查询 | `202` |
| `UNKNOWN` | 本次未拿到肯定的发布确认 | `503` |
| `SUCCEEDED` 或 `FAILED` | 已有消费者写入的结果 | `200` |

## F 同一个申请号重试会走哪条路

| 再次提交 `R1` 时的数据 | `submit()` 的动作 |
| --- | --- |
| MySQL 已存业务结果 | 核对参数后返回原结果 |
| MySQL 无结果，Redis 有命令且有确认标记 | 返回 `ACCEPTED` |
| MySQL 无结果，Redis 有命令但无确认标记 | 取原命令再尝试发布 |
| MySQL 或 Redis 的旧记录与本次参数不同 | 返回申请号绑定冲突 |

第三种情况下，若原消息其实已经入队，补发可能让同一个申请号出现在两个 Stream 位置。消费者按场次和申请号查结果。如果已经处理过，它推进消费位置后结束，避免再次执行业务。

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=116-123
```
