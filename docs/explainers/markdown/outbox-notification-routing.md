---
template: doc
lang: zh
title: 让通知任务和 RabbitMQ 发布 Job 各管各的事件
subtitle: 共用一张 Outbox 表，按事件类型划清处理范围
file: outbox-notification-routing
---

这一步只限制旧通知流程的读取范围。先把两类事件分开，再让取消预约产生真正的候补分配信号。

> 现状：通知 Job 已限定为 `WAITLIST_SUCCESS` 和 `ACTIVITY_CHANGED`；候补分配事件由发布 Job 处理。下文保留当时的迁移步骤。

## A 同一张表里有两条待处理事件

假设场次 100 有两件事：小陈已经候补成功，系统要给他发一条站内通知；另一次预约取消又释放了一个名额，系统要通知候补分配程序去检查容量。

```flow
Outbox 表 -> 旧通知任务: WAITLIST_SUCCESS 或 ACTIVITY_CHANGED
旧通知任务 -> 生成站内通知: 例如告诉小陈已转正
Outbox 表 -> RabbitMQ 发布 Job: WAITLIST_CAPACITY_AVAILABLE
RabbitMQ 发布 Job -> 候补分配队列: 提示场次 100 可能有名额
```

现在，旧任务的 `selectPendingIds()` 只看业务状态 `PENDING`、重试时间和游标。名额释放事件如果也满足这些条件，就会被旧任务选中。`processOne()` 不认识这种事件，会抛出“暂不支持该事件类型”。旧任务随后还可能给它登记一次**通知处理失败**。

因此，分工看 `event_type`。`status` 是业务处理状态，`publish_status` 是 RabbitMQ 发布进度。RabbitMQ 确认收到消息，不代表候补分配已经完成。

## B 先在扫描时排除非通知事件

打开 [OutboxEventMapper.java](D:/Springboot/localhub/src/main/java/com/localhub/outbox/mapper/OutboxEventMapper.java:103)。在 `selectPendingIds()` 的 SQL 中加入类型白名单，方法签名、游标和排序都不变。

```java title="替换 selectPendingIds() 原有的 @Select"
@Select("""
        SELECT id
        FROM outbox_event
        WHERE status = 'PENDING'
            AND event_type IN ('WAITLIST_SUCCESS', 'ACTIVITY_CHANGED')
            AND next_retry_at <= #{now}
            AND (
                #{afterEventId} IS NULL
                OR id > #{afterEventId}
            )
        ORDER BY id
        LIMIT #{limit}
        """)
```

在 SQL 中先过滤，名额释放事件就不会占用旧通知任务的批次名额。这里列出通知任务确实支持的类型。以后新增其他 MQ 事件，旧任务也不会选中。

## C 再守住按 ID 直接调用的入口

只改扫描还不够。现在有三处代码会直接调用 `selectByIdForUpdate()`：正常处理、失败登记和人工重试。它们都属于旧通知流程。给这个加锁查询加同样的类型限制，就不用在三个 Service 里各写一遍判断。

```sql title="selectByIdForUpdate() 的 WHERE 至 FOR UPDATE"
WHERE id = #{eventId}
    AND event_type IN ('WAITLIST_SUCCESS', 'ACTIVITY_CHANGED')
FOR UPDATE
```

保留原来的查询列、`@Options` 和方法签名。把方法注释改为“在事务中锁定并读取一条本地通知事件；找不到或类型不属于本地通知时返回 null”。

| 直接传入名额释放事件的 ID | 现有调用方拿到 `null` 后会怎么做 |
|---|---|
| `processOne()` | 返回 `false`，不生成通知 |
| `recordFailure()` | 返回 `false`，不更新业务失败次数 |
| `retryDeadEvent()` | 返回 HTTP 404，表示本地通知重试入口找不到这条事件 |

这条限制不会影响 RabbitMQ 发布。发布流程用的是自己的候选查询、领取更新和正文查询，不调用这个加锁查询。

## D 管理员列表也保持同一范围

当前管理列表展示业务处理状态和失败次数。配套的人工重试接口只处理本地通知。本轮让列表和重试入口采用同一范围，避免管理员看到无法在此重试的候补信号。

在 `countForAdmin()` 和 `selectPageForAdmin()` 中，把原来的状态条件改为：

```sql title="管理列表的总数与分页查询使用同一条件"
WHERE status = #{status}
    AND event_type IN ('WAITLIST_SUCCESS', 'ACTIVITY_CHANGED')
```

两条查询要一起改。只过滤分页内容，页面上的总数仍会把 MQ 事件算进去。保留 `#{status}` 写法，继续让项目现有的枚举映射绑定数据库值。

### 候补分配发布失败，管理员在哪里看？

管理员应该看得到。可以在同一个后台页面分成「通知处理」和「MQ 发布」两个标签页。两边读取同一张 Outbox 表，但筛选字段和重试入口不同。

| 管理视图 | 用哪个状态筛选 | `DEAD` 表示什么 |
|---|---|---|
| 通知处理 | `status` | 通知生成停止自动重试 |
| MQ 发布 | `publish_status` | 发布端停止自动尝试，不能断定 RabbitMQ 没收到 |

例如场次 100 的事件可能同时是 `status=PENDING` 和 `publish_status=DEAD`。管理员应该在 MQ 发布视图看到它。旧重试接口只恢复通知处理状态，不会恢复发布进度。

两个接口已实现，沿用现有的 `ADMIN` 权限。发布列表默认筛选 `DEAD`，也可以传 `publishStatus=READY`、`PUBLISHING` 或 `CONFIRMED`。返回发布领取次数、最近失败摘要和时间，不返回消息正文或领取标识。

```http title="查询发布异常并登记重发（请求示例）"
GET /api/admin/outbox-events/publications?publishStatus=DEAD&pageNum=1&pageSize=20

POST /api/admin/outbox-events/publications/{eventId}/retry
Content-Type: application/json

{
  "requestId": "3bb2d926-8660-42d9-a473-29a60763b4c1",
  "reason": "已修复路由"
}
```

假设事件 E1 已用完 5 次发布领取。管理员排查原因后提交重发请求。服务先锁住 E1，再检查请求是否已登记。新请求只允许恢复发布 `DEAD`，旧请求原样提交不会再次恢复。

事务把操作审计和发布状态一起提交。审计沿用 `outbox_event_retry_log`，记录操作人、理由及恢复前的发布次数和错误摘要。发布状态改为 `READY`，领取次数清零。事件 ID、正文和业务处理状态不变。

HTTP 成功只表示登记完成。发布 Job 启用后才会重新领取发送。重发沿用原事件 ID，便于消费者识别重复消息。

[Spring：事务回滚规则](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/rolling-back.html)

## E 写完后验证这两个方向

- 插入一条到期通知和一条到期候补信号：旧通知扫描只返回前者，RabbitMQ 发布扫描只返回后者
- 把候补信号的 ID 直接传给旧通知的处理、失败登记和人工重试：不改状态、不增失败次数，也不写人工重试日志
- 管理列表的总数和记录都排除候补信号；旧通知原有的生成和重试照常

管理接口和相关回归共 109 项通过。真实 MySQL 验证了发布状态筛选、重复请求不再恢复、恢复失败时审计回滚。HTTP 测试验证了管理员权限和参数校验。不需要数据库迁移。

取消预约还沿用现有流程。候补分配队列尚无业务消费者，先补消费端并验证重复消息不会重复分配。之后再接入真实取消请求。

[MyBatis 官方文档：Mapper 注解与查询选项](https://mybatis.org/mybatis-3/java-api.html#mapper-annotations)
