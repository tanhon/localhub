---
title: Outbox 发布接入第四步：失败退避与尝试上限
subtitle: 能写下失败就安排重试，没写下结果也能在到期后收尾
file: outbox-publication-retry
template: doc
lang: zh
---

> 现状：发布 Job 已调用本页的失败登记机制，管理员可以人工重发发布失败事件。这不等于重放已归档死信。

## A 先走一条失败路径

事件 E1 第一次领取后，发送器发现消息被退回。未来的发布 Job 捕获异常，调用事务 Service 登记失败。此时还没耗尽领取次数，所以让 E1 回到 READY，十秒后才可再领。

```flow LR
发布失败 -> 核对领取标识
核对领取标识 -> READY等待重试: 仍有领取次数
核对领取标识 -> DEAD停止自动发布: 次数已耗尽
核对领取标识 -> 忽略旧结果: 标识不匹配
```

本轮先用 **最多 5 次领取、失败后等 10 秒** 的学习设置。不是生产调优结论，也不保证十秒整开始重试。

计数在领取成功时增加。记录失败不再加一，否则一次尝试会被算两次。

## B 给领取条件加上次数上限

在 `D:/Springboot/localhub/src/main/java/com/localhub/outbox/service/impl/OutboxPublicationServiceImpl.java` 的字段区添加：

```java title="OutboxPublicationServiceImpl.java · 本轮学习默认值"
/** 单条事件自动发布允许的最大领取次数 */
private static final int MAX_PUBLISH_ATTEMPTS = 5;

/** 记录失败后到下一次允许领取之间的等待秒数 */
private static final long PUBLISH_RETRY_DELAY_SECONDS = 10L;
```

在现有 `OutboxEventMapper.tryClaimForPublish()` 的 WHERE 中，紧接事件类型条件增加：

```sql title="只加到领取UPDATE，不加到候选查询"
AND publish_attempt_count < #{maxAttempts}
```

方法参数最后增加 `@Param("maxAttempts") int maxAttempts`。在 Service 调用该方法时，最后传入 MAX_PUBLISH_ATTEMPTS。

**不要在候选查询里排除已达上限的事件。** 例如第 5 次领取后进程崩溃，事件会留在 PUBLISHING。后续仍要查到它，才能在到期后标记 DEAD。

这里的上限约束领取次数。它不等于 broker 实际收到消息的次数，也不消除确认丢失后的重复投递。

## C 新增 Mapper：登记已知的发送失败

把方法加到 `D:/Springboot/localhub/src/main/java/com/localhub/outbox/mapper/OutboxEventMapper.java`：

```java title="OutboxEventMapper.java · 失败后退避或停止"
/**
 * 仅记录当前尝试的失败，按已领取次数决定继续重试或停止
 *
 * @return 更新行数，0表示本次尝试已经不能回写
 */
@Update("""
        UPDATE outbox_event
        SET publish_status = CASE
                WHEN publish_attempt_count >= #{maxAttempts} THEN 'DEAD'
                ELSE 'READY'
            END,
            next_publish_at = CASE
                WHEN publish_attempt_count >= #{maxAttempts} THEN NULL
                ELSE #{nextPublishAt}
            END,
            publish_attempt_id = NULL,
            publish_lease_until = NULL,
            publish_last_error = #{errorSummary},
            updated_at = #{now}
        WHERE id = #{eventId}
          AND event_type = #{eventType}
          AND publish_status = 'PUBLISHING'
          AND publish_attempt_id = #{attemptId}
        """)
int markPublishFailed(
        @Param("eventId") String eventId,
        @Param("eventType") OutboxEventType eventType,
        @Param("attemptId") String attemptId,
        @Param("maxAttempts") int maxAttempts,
        @Param("nextPublishAt") LocalDateTime nextPublishAt,
        @Param("errorSummary") String errorSummary,
        @Param("now") LocalDateTime now
);
```

CASE 在同一次更新中使用数据库里的领取次数。未耗尽就写 READY 和重试时间；耗尽就写 DEAD，并清空下次发布时间。

失败也要核对领取标识。A 发错路由键后返回得慢，如果 B 已接手，A 不能把 B 的状态改回 READY。

## D 新增 Mapper：处理最后一次领取后崩溃

假设 E1 第 5 次领取后直接崩溃。没有任务调用 markPublishFailed()，所以需要第二条更新，为已到期的事件结束自动发布。

```java title="OutboxEventMapper.java · 关闭已耗尽的可领取事件"
/** 将已经到期且次数耗尽的事件转为DEAD，不抢占仍有效的领取 */
@Update("""
        UPDATE outbox_event
        SET publish_status = 'DEAD',
            publish_attempt_id = NULL,
            publish_lease_until = NULL,
            next_publish_at = NULL,
            publish_last_error = 'PublishAttemptLimitReached',
            updated_at = #{now}
        WHERE id = #{eventId}
          AND event_type = #{eventType}
          AND publish_attempt_count >= #{maxAttempts}
          AND (
              (publish_status = 'READY' AND next_publish_at <= #{now})
              OR
              (publish_status = 'PUBLISHING' AND publish_lease_until <= #{now})
          )
        """)
int markPublishExhausted(
        @Param("eventId") String eventId,
        @Param("eventType") OutboxEventType eventType,
        @Param("maxAttempts") int maxAttempts,
        @Param("now") LocalDateTime now
);
```

只处理当前仍可领取且已达上限的记录。仍持有有效领取的任务可以正常完成第 5 次发布，不会被提前关闭。

DEAD 表示停止自动发布。尤其在崩溃或确认丢失时，它不能证明消息从未抵达 RabbitMQ。

## E 把两条更新接入现有短事务 Service

### 原领取方法的签名不变

在 OutboxPublicationServiceImpl.claimForPublish() 中，替换调用 Mapper 和处理零行的部分。其余校验、读正文和返回凭证不变。

```java title="claimForPublish() · 替换领取与零行分支"
int claimedRows = events.tryClaimForPublish(
        eventId,
        eventType,
        attemptId,
        now,
        now.plusSeconds(leaseSeconds),
        MAX_PUBLISH_ATTEMPTS
);

if (claimedRows == 0) {
    // 只关闭已到时间且领取次数耗尽的记录
    events.markPublishExhausted(
            eventId,
            eventType,
            MAX_PUBLISH_ATTEMPTS,
            now
    );
    return Optional.empty();
}
```

领取失败返回零行有多个原因。第二条更新会再次核对条件，只有次数耗尽且已到时间才改状态。调用方仍将空 Optional 理解为“本次没有发送权”。

### 在接口和实现类增加失败登记

在 OutboxPublicationService 接口加入：

```java title="OutboxPublicationService.java · 新增接口方法"
/**
 * 登记本次发布失败，按次数安排退避或停止自动发布
 *
 * @param claim 本次发布使用的领取凭证
 * @param failure 发送或构造消息时产生的运行时异常
 * @return true表示已登记，false表示当前尝试不能回写
 */
boolean recordPublishFailure(
        OutboxPublicationClaim claim,
        RuntimeException failure
);
```

在 OutboxPublicationServiceImpl 中加入：

```java title="OutboxPublicationServiceImpl.java · 失败登记实现"
/** {@inheritDoc} */
@Override
@Transactional(isolation = Isolation.READ_COMMITTED)
public boolean recordPublishFailure(
        OutboxPublicationClaim claim,
        RuntimeException failure
) {
    if (claim == null || failure == null) {
        throw new IllegalArgumentException("发布失败登记参数不合法");
    }
    LocalDateTime now = utcNow();
    // 只保存异常类型，不直接保存可能包含敏感内容的异常消息
    String errorSummary = failure.getClass().getSimpleName();

    return events.markPublishFailed(
            claim.eventId(),
            claim.eventType(),
            claim.attemptId(),
            MAX_PUBLISH_ATTEMPTS,
            now.plusSeconds(PUBLISH_RETRY_DELAY_SECONDS),
            errorSummary,
            now
    ) == 1;
}
```

后续 Job 在构造消息或发送抛出运行时异常时调用这个方法。正常确认返回时，调用 `confirmPublished()`。线程中断单独处理，不登记为普通发送失败；未写结果的领取由到期机制恢复。

## F 写完后验证什么？

本轮只写 Mapper 和事务 Service，不挂发布 Job。现有通知的处理次数、状态和重试时间全部保留。

重点验证：失败回 READY 且十秒前不可领；达到上限后进入 DEAD；第 5 次领取崩溃后能收尾；旧标识不能登记失败。

原 Mapper 的两个测试调用需要补 maxAttempts 参数。你写完核心代码后，我会同步调整测试并运行，不要求你修改测试。

下一步再接 Job 和发送服务。此前仍不能从真实取消预约路径生成 MQ 事件，先完成旧通知 Job 的类型隔离。

[MySQL：UPDATE 的表达式与条件](https://dev.mysql.com/doc/refman/8.4/en/update.html)
