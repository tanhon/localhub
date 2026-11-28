---
title: Outbox 发布接入第二步：领取与条件回写
subtitle: 查到事件只是候选，更新成功并提交后才拥有领取权
file: outbox-publication-mapper
template: doc
lang: zh
---

> 现状：Mapper、发布状态与领取条件已经落地。下文保留逐步实现过程，不要重复新增字段或方法。

## A 先走通一次领取

假设事件 E1 已写入数据库，发布状态为 READY。发送任务 A、B 同时查到了它；A 提交领取结果时，有效期尚未到达。

```timeline v
查找候选 | A、B都查到E1 | 两者都还没有领取权
争取领取 | A先条件更新成功 | E1变为PUBLISHING，记录attempt-A和有效期
领取结果 | A提交后，B的条件不再满足 | A可以发送，B更新零行并跳过
确认回写 | A收到ACK且未收到Return | 核对attempt-A，登记CONFIRMED
```

**查询只是提供候选 ID。领取权来自数据库的条件更新，而不是从 Java 查询结果推断。**

发布状态映射和三条 Mapper 方法已由你写好。F 节记录真实 MySQL 的验证结果。暂不新增调度，也不从取消预约接口登记新事件。

## B 对应数据库字段，新增 Java 映射

回看旧库升级过程时，先核对[上一节增量 SQL](../html/outbox-publication-schema.html)涉及的列。已升级的数据库不重复执行。否则 BaseMapper 生成的查询可能访问尚不存在的新列。

在 `D:/Springboot/localhub/src/main/java/com/localhub/outbox/domain/OutboxPublishStatus.java` 新建枚举：

```java title="OutboxPublishStatus.java · 完整代码"
package com.localhub.outbox.domain;

import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/** 事件的RabbitMQ发布进度，与业务处理状态分开 */
@Getter
public enum OutboxPublishStatus {

    READY("READY"),
    PUBLISHING("PUBLISHING"),
    CONFIRMED("CONFIRMED"),
    DEAD("DEAD");

    @EnumValue
    private final String databaseValue;

    OutboxPublishStatus(String databaseValue) {
        this.databaseValue = databaseValue;
    }
}
```

`@EnumValue` 指定数据库中保存的值。旧通知的 publish_status 是 SQL NULL，在 Java 中对应 null，不需要另造一个枚举常量。

在现有 `D:/Springboot/localhub/src/main/java/com/localhub/outbox/domain/OutboxEvent.java` 中，添加下面六个字段。原来的 status 与 retryCount 等字段保留。

```java title="OutboxEvent.java · 新增字段"
private OutboxPublishStatus publishStatus;
private String publishAttemptId;
private LocalDateTime publishLeaseUntil;
private LocalDateTime nextPublishAt;
private Long publishAttemptCount;
private String publishLastError;
```

同包中的枚举不需要导入；LocalDateTime 已存在。字段沿用项目的驼峰映射，publishStatus 对应 publish_status。领取次数用 Long，对应能超过有符号 int 上限的 INT UNSIGNED。

在 `D:/Springboot/localhub/src/main/java/com/localhub/outbox/domain/OutboxEventType.java` 增加事件类型：

```java title="OutboxEventType.java · 枚举常量"
WAITLIST_SUCCESS("WAITLIST_SUCCESS"),
ACTIVITY_CHANGED("ACTIVITY_CHANGED"),
WAITLIST_CAPACITY_AVAILABLE("WAITLIST_CAPACITY_AVAILABLE");
```

新增类型只是让代码能识别事件，不会自动写入数据库，也不会让旧通知处理器支持该类型。

## C 第一条 SQL：找可能可以领取的事件

下面三个方法都加到已有的 `D:/Springboot/localhub/src/main/java/com/localhub/outbox/mapper/OutboxEventMapper.java`。增加 `import com.localhub.outbox.domain.OutboxEventType;`，其余注解导入已有。

```java title="OutboxEventMapper.java · 查询候选"
/** 查询指定类型下已到时间的待发布事件和领取已到期的事件 */
@Select("""
        SELECT id
        FROM outbox_event
        WHERE event_type = #{eventType}
          AND (
              (publish_status = 'READY' AND next_publish_at <= #{now})
              OR
              (publish_status = 'PUBLISHING' AND publish_lease_until <= #{now})
          )
        ORDER BY CASE publish_status
                     WHEN 'READY' THEN next_publish_at
                     ELSE publish_lease_until
                 END,
                 id
        LIMIT #{limit}
        """)
List<String> selectPublishCandidateIds(
        @Param("eventType") OutboxEventType eventType,
        @Param("now") LocalDateTime now,
        @Param("limit") int limit
);
```

READY 比较下次允许发布时间，PUBLISHING 比较领取截止时间。旧通知的 publish_status 为 NULL，不会被查出。

CASE 将两类可领取时间用于同一排序，id 解决时间相同的排序。LIMIT 约束返回条数，不保证扫描量或查询耗时；实际计划后续再验证。

用 `#{eventType}` 绑定枚举。MyBatis-Plus 读取 @EnumValue，不写 `#{eventType.databaseValue}`。

## D 第二条 SQL：真正领取

```java title="OutboxEventMapper.java · 条件领取"
/** 仅在事件当前仍可领取时，登记一次新的发布尝试 */
@Update("""
        UPDATE outbox_event
        SET publish_status = 'PUBLISHING',
            publish_attempt_id = #{attemptId},
            publish_lease_until = #{leaseUntil},
            publish_attempt_count = publish_attempt_count + 1,
            next_publish_at = NULL,
            updated_at = #{now}
        WHERE id = #{eventId}
          AND event_type = #{eventType}
          AND (
              (publish_status = 'READY' AND next_publish_at <= #{now})
              OR
              (publish_status = 'PUBLISHING' AND publish_lease_until <= #{now})
          )
        """)
int tryClaimForPublish(
        @Param("eventId") String eventId,
        @Param("eventType") OutboxEventType eventType,
        @Param("attemptId") String attemptId,
        @Param("now") LocalDateTime now,
        @Param("leaseUntil") LocalDateTime leaseUntil
);
```

**不能因为查询已经检查过，就删掉 UPDATE 中的状态和时间条件。** 两次 SQL 之间，另一个发送任务可能已经领取。

领取事务使用 READ_COMMITTED。InnoDB 对同一行的更新需要协调行锁。A 提交后，B 的更新条件按当前记录判断，不能沿用最初查到的 READY。

更新一行才算领到；更新零行是正常竞争结果，也可能是事件尚未到时间。执行失败则是数据库异常，不能当作更新零行。

过期的 PUBLISHING 可以直接被接手。每次领取生成新的 UUID 和有效期，原 eventId 保持不变。领取次数增加，不等于消息已经发送。

后续 Service 会在尝试领取时传入当前 UTC 时间，以及晚于当前时间的截止时刻。不要复用扫描开始时的时间。等锁也可能消耗有效期，五秒确认等待不能直接当成完整的领取有效期。

## E 第三条 SQL：只允许本次尝试确认发布

```java title="OutboxEventMapper.java · 登记发布确认"
/** 仅由仍持有领取标识的尝试登记发布确认 */
@Update("""
        UPDATE outbox_event
        SET publish_status = 'CONFIRMED',
            publish_attempt_id = NULL,
            publish_lease_until = NULL,
            publish_last_error = NULL,
            updated_at = #{now}
        WHERE id = #{eventId}
          AND event_type = #{eventType}
          AND publish_status = 'PUBLISHING'
          AND publish_attempt_id = #{attemptId}
        """)
int markPublishConfirmed(
        @Param("eventId") String eventId,
        @Param("eventType") OutboxEventType eventType,
        @Param("attemptId") String attemptId,
        @Param("now") LocalDateTime now
);
```

这里只更新发布进度，不改业务 status，也不填 processedAt。发送成功不表示消费者已完成候补转正。

如果 B 已经接手，数据库中的标识变为 attempt-B。此时即使状态仍是 PUBLISHING，A 用 attempt-A 回写也只会更新零行。

本版按领取标识判断回写归属。有效期到达只允许接手；如果还没人接手，原尝试仍可以登记结果。接手和回写竞争时，由先成功的条件更新决定后续状态。

## F 验证结果与下一步

新增 OutboxPublicationMapperIT，六项真实 MySQL 测试全部通过。测试只操作自己创建的事件，结束后按 ID 清理，没有发送业务消息。

| 用例 | 实际验证 |
|---|---|
| 查询候选 | READY 按发布时间筛选，PUBLISHING 按到期时间筛选，限制候选数量 |
| 不可领取的事件 | 未到时间、已确认、DEAD、NULL 发布状态和其他类型均不会被领取 |
| 并发领取 | 两个线程都查到同一事件；独立事务更新结果分别为 1 和 0 |
| 到期接手 | 更新尝试标识和有效期，旧标识回写为 0 |
| 确认回写 | 只接受当前尝试，不改变业务状态和原有重试字段 |
| 领取回滚 | 状态、领取次数和标识一起恢复，事件仍可被领取 |

候选查询原来把 READY 的时间条件写成 next_retry_at。让两套时间一早一晚，测试复现了误选和漏选；经你授权，只将该处改为 next_publish_at，重新验证通过。

本轮还补齐了枚举、实体字段和 Mapper 的注释。重点说明返回值、两个 UTC 时间的用途，以及先提交领取再发送的要求。

下一步写短事务 Service、失败退避和尝试耗尽处理。新增事件真正入库前，还要隔离旧通知 Job 的查询和处理入口。

这一步验证领取规则，不等于发布 Job、线程池或多队列已经接入，也不代表测得了性能数据。

### 对照资料

- [MySQL：InnoDB 隔离级别与 UPDATE 锁定规则](https://dev.mysql.com/doc/refman/8.4/en/innodb-transaction-isolation-levels.html)
- [MyBatis-Plus：枚举映射](https://baomidou.com/en/guides/auto-convert-enum/)
- [MyBatis-Plus：下划线到驼峰映射](https://baomidou.com/en/reference/#mapunderscoretocamelcase)
