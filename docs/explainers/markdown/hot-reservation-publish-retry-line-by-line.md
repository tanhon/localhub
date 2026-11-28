---
title: 热点预约发布重试逐行讲解
lang: zh
template: doc
---

先用一笔申请 R1 串起所有代码。用户提交后没拿到发布确认，R1 留在 Redis。维护可以领取它补发，或用已经落库的结果结算它。暂停时，维护检查整个待发集合，再决定能否发屏障。

## A 定位五个键和这次调用

```flow LR
submit 未拿到确认 -> Redis 保留原命令
维护任务 -> 同步已有 MySQL 结果
同步已有 MySQL 结果 -> Lua 领取到期命令
Lua 领取到期命令 -> RabbitMQ 发布
RabbitMQ 发布 -> Redis 清理确认记录: 确认成功时
RabbitMQ 发布 -> Redis 写入退避时间: 未确认时
Redis 清理确认记录 -> 检查待发总数 -> 尝试发布屏障
Redis 写入退避时间 -> 检查待发总数
```

`KEYS[1]` 是 `state`，`KEYS[2]` 是 `requests`，`KEYS[3]` 是 `users`，`KEYS[4]` 是 `publish-pending`，`KEYS[5]` 是 `inflight`。同一场次的五个键使用同一个 Redis Cluster 标签。以下行号对应当前源码。连续的括号、空行和注释与所属语句一起读。

## B 逐行读领取脚本

```lua src=src/main/resources/lua/hot-reservation-claim-publish-retry.lua lines=1-27
```

| 行 | 怎样读 |
| --- | --- |
| 4 | `HGET` 读 `state.generation`。`~=` 表示不等，`ARGV[1]` 是 Java 传的代次 |
| 5 | `or` 接上第二个失败条件。`requests` 的 `_generation` 也必须匹配 |
| 6 | `ZSCORE` 读 `_` 的分数。缺少成员时，`not` 条件成立。它的合法分数 `0` 在 Lua 中为真 |
| 7–8 | 任一条件失败，返回空数组并结束当前脚本 |
| 10 | `TIME` 取 Redis 节点时间，包含 Unix 秒与这一秒内的微秒 |
| 11 | 秒乘 1000，微秒除以 1000 向下取整，两项相加得到毫秒 |
| 13 | 从分数区间 `(0, now]` 取第一项。`LIMIT 0 1` 表示从偏移 0 起最多取一项。分数为 0 的占位成员被排除 |
| 16 | `#due` 是返回的成员数。没有到期成员就返回空数组 |
| 18–19 | `due[1]` 是申请号。`..` 拼成字段名 `publish-retry:R1` |
| 20 | `HINCRBY` 原子递增领取序号。Java 会在发布没拿到确认时带上这个序号 |
| 23 | `ZADD XX` 更新已存在的成员。分数暂时改为领取时间加占用期 |
| 25–27 | 从 `cmd:R1` 读取原命令，连同领取序号返回 |

例如 Redis 在 `10:00:00.000` 第一次领取 R1，占用期限默认到 `10:00:04.250`。这期间另一个维护实例会跳过 R1。如果第一次发布在 `10:00:00.100` 返回未确认，下面的脚本把 R1 改为 `10:00:00.350` 后可重试。

```lua src=src/main/resources/lua/hot-reservation-defer-publish-retry.lua lines=1-12
```

第 3–6 行检查代次和领取序号。第 8–10 行读取 Redis 当前时间，以这次返回为起点计算退避。`250 × 2^min(序号 − 1, 4)` 将退避限定在 250 ms 到 4 秒。第 12 行使用 `XX`，因此已经确认或结算移除的成员不会被加回。

## C 逐行读队列统计脚本

```lua src=src/main/resources/lua/hot-reservation-publish-queue.lua lines=1-23
```

| 行 | 怎样读 |
| --- | --- |
| 2–4 | 依次验证状态代次、命令 Hash 代次、待发队列的占位成员 |
| 5–6 | 校验失败返回空数组。Java 据此得知队列无法确认 |
| 8 | 统计全部待发成员，再减去 `_`。未来才可重试的成员也计入 |
| 11 | 只查数量，或没有待发布申请时，直接返回只含数量的数组 |
| 13 | 按原登记时间读 `inflight`，排除 `_`。`WITHSCORES` 返回 `申请号、分数、申请号、分数` |
| 15 | 循环每次跨两格，所以 `i` 指向申请号，`i+1` 指向其原登记时间 |
| 16 | 用 `ZSCORE` 判断这笔在途申请是否仍在待发队列。已确认发布的成员直接跳过 |
| 17–18 | 找到第一个匹配者后读取 Redis 时间，并换算为毫秒 |
| 19 | 返回待发布数量和最早一笔待发布申请的等待时长。`math.max` 把负值修正为 0 |
| 20–21 | 结束条件和循环 |
| 23 | 队列有数量但没在 `inflight` 找到匹配时，只返回数量 |

`oldestPendingAgeMs` 表示最早一笔仍待发布的申请，从首次登记到查询时已经等了多少毫秒。例如，A 登记最早但已收到发布确认，统计会跳过 A。B 仍待发布，在 `10:00:03` 登记，查询时间是 `10:00:10`，则返回 `7000`。B 补发后进入退避，等待时长仍从 `10:00:03` 算起。屏障只查数量，因此不会执行这段扫描。

## D Java 怎样调用 Lua 并读取结果

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationCacheImpl.java lines=163-188
```

| 位置 | 怎样读 |
| --- | --- |
| 163–165 | 调确认脚本，传当前场次的键、命令代次及申请号 |
| 171–176 | 调领取脚本。场次控制代次是 `ARGV[1]`，两倍确认配置加 250 ms 作为 `ARGV[2]` |
| 179–180 | 空列表表示没有领取。否则把第一项反序列化为命令，第二项作为领取序号 |
| 184–187 | 发布未确认时，把原命令的代次、申请号及领取序号一并传给退避脚本 |
| 194–202 | 执行统计脚本，传 `0` 只查待发总数。空列表转成 `null`，合法数量可以是 `0` |
| 209–222 | 同一脚本传 `1`，读取待发数量和可选的最老等待时间 |

`PublishRetry` 封装领取脚本返回的原命令和序号。`settle()` 把代次、申请号、Stream 位置、正式余量和候补数传给结算脚本。脚本返回 `1` 表示结算成功。

## E 维护任务逐行怎样补发

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=541-566
```

| 行 | 怎样读 |
| --- | --- |
| 40–41 | 定义单场次每轮最多启动 8 次补发，以及 500 毫秒的启动预算 |
| 541–544 | 用 `nanoTime` 计时。循环单场次每轮最多 8 次 |
| 546 | 达到启动预算后退出本轮补发 |
| 548–550 | 领取一项到期申请和序号。没有到期申请时退出 |
| 552–555 | 发布确认后清除待发项。未确认时从返回起计算退避，并校验仍是这次领取 |
| 563–566 | 查询待发总数。数量明确且大于零时，排空仍需继续 |

`tickSession()` 的 420–434 行先处理待同步结果。旧代次结果直接加入可标记列表。当前代次结果在 Redis 结算成功后才加入。批量标记之后开始补发。

## F 逐行看维护如何决定发屏障或清理

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=433-464
```

| 行 | 怎样读 |
| --- | --- |
| 433–434 | 完成结果同步后，尝试补发当前代次的到期命令 |
| 436–441 | 到 `RECOVERED` 时复查待发，再决定是否恢复 |
| 445–450 | 按阶段、`barrierAfter` 和待发数决定是否发屏障 |
| 452–463 | 以数据库屏障 ID 构造系统命令。带入当前代次和应用时间，用 `Long.MAX_VALUE` 作为发布截止字段 |

`resume()` 在事务中锁定场次。阶段允许并且没有待发记录时，推进代次并重新预热。`tickSession()` 处理 `DISABLING` 时也先复查待发。仍有记录就重新进入移除排空。暂停场次结束满七天后，退役前再锁定并复查。

## G 确认和结算分别怎样移除待发记录

```lua src=src/main/resources/lua/hot-reservation-accepted.lua lines=1-11
```

| 文件和行 | 怎样读 |
| --- | --- |
| 确认 2 | 命令代次与缓存不一致时返回 `0` |
| 确认 4 | `HEXISTS` 查原命令是否还存在。不存在时退出 |
| 确认 6 | 写 `accepted:R1=1`，该标记用于同号再次提交 |
| 确认 8 | 把 R1 从待发有序集合移除 |
| 确认 9 | 删除 R1 的补发退避档位 |
| 确认 11 | 返回 `1` 表示脚本完成 |
| 结算 3–11 | 校验结果代次和五个键的存在性，失败返回 `0` |
| 结算 13–14 | 把结果位置和已有快照位置转成数字 |
| 结算 17–23 | 仅用更新位置的结果覆盖快照位置、正式余量和候补人数 |
| 结算 26 | 只有当前请求确实从 `inflight` 移除时，才进入释放临时记录的分支 |
| 结算 27–29 | 从 Hash 取原命令。有记录才解析 JSON |
| 结算 30 | 原命令是 `RESERVE` 时把预占数减一 |
| 结算 32–34 | 用户索引仍指向本申请时才删除，避免误删其他申请 |
| 结算 37–38 | 即使发布确认没回来，已有数据库结果也能清掉待发成员和退避档位 |
| 结算 41–43 | 写 `done:R1`，返回 `1` |

```lua src=src/main/resources/lua/hot-reservation-settle.lua lines=1-23
```

```lua src=src/main/resources/lua/hot-reservation-settle.lua lines=25-43
```

同一结果重复同步时，第二次移除 `inflight` 会得到 `0`，预占数只扣一次。

## H 管理接口和测试怎样把链路串起来

| 文件和行 | 怎样读 |
| --- | --- |
| `HotReservationController.java` 100 | 注册 GET 路由 `/api/admin/hot-sessions/{sessionId}/publish-backlog` |
| 控制器 101–102 | 路径参数要求为正数，调用生命周期服务并包装成功响应 |
| `HotReservationLifecycle.java` 24 | 声明管理查询的服务方法 |
| `HotReservationLifecycleImpl.java` 330–335 | 按场次查 MySQL 控制行。控制行不存在时抛 `NOT_FOUND` |
| 生命周期 337–343 | 声明统计对象并读取该代次的 Redis 统计。访问异常时用空值表示不可确认 |
| 生命周期 345–346 | 组装场次、代次、阶段、待发布数量和等待时长 |
| `HotPublishBacklog.java` 4–5 | `record` 定义返回字段。待发布数量和等待时长用可以为空的 `Long` |
| `measurePublishBacklogAcrossPause` | 校验发屏障时待发数为 0，屏障后没有首次出现的申请号。核对预先入队的成功申请、正式订单数和结果数 |
| `probeResumeWithUnpublishedRequest` | 校验带积压的排空状态和遗留暂停状态无法恢复。发布恢复后，原申请可查到超期失败 |
| `probeRetryFairness` | 验证补发预算、跳过退避中的队首申请，以及尾部到达终态 |
| `probeParallelRetryClaim` | 验证并发实例领取不同申请，过期领取不能覆盖新分数，已确认的申请不会被重新放回 |
| `HotReservationControllerTest.java` 75 起 | 验证管理员可看统计，并检查返回字段及访问限制 |
| `run-hot-reservation-tests.py` 55、99–100 | 声明故障探针参数，并选择运行对应集成测试 |
