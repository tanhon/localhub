---
title: Outbox 发布接入第三步：短事务 Service
subtitle: 领取并读回消息数据，提交后再交给发送器
file: outbox-publication-service
template: doc
lang: zh
---

> 现状：发布 Service 已由 `OutboxPublicationJob` 调用。下文保留接口与事务边界的实现过程。

## A 从一条事件看这层 Service 的作用

假设场次 100 对应的事件 E1 已进入 READY。未来的 Job 查到 E1 后，调用 Service 尝试领取。

```sequence num
Job -> Outbox发布Service: 尝试领取E1
Outbox发布Service -> MySQL: 更新状态、标识、有效期，再读取正文
MySQL --> Outbox发布Service: 领取事务提交成功
Outbox发布Service --> Job: 返回领取结果
Job -> RabbitMQ发送器: 事务外发送并检查确认
Job -> Outbox发布Service: 带着本次领取标识登记成功
Outbox发布Service -> MySQL: 条件更新并提交
```

**本轮只写两个 Service 方法。** 上图的 Job 调度和发送调用是后续流程，当前不要接入。

Mapper 负责执行一条 SQL。Service 负责把“领取更新”和“读回消息数据”放在同一事务内，并把结果交给未来的 Job。

## B 新建一个领取结果对象

文件：`D:/Springboot/localhub/src/main/java/com/localhub/outbox/domain/OutboxPublicationClaim.java`

```java title="OutboxPublicationClaim.java · 完整代码"
package com.localhub.outbox.domain;

/**
 * 本次发布尝试所需的数据，不是数据库实体
 *
 * @param eventId 稳定的事件ID，重发时不变
 * @param eventType 后续用于选择发送器的事件类型
 * @param attemptId 本次领取标识，登记结果时必须带回
 * @param payloadJson 事件正文，供事务外的发送流程使用
 */
public record OutboxPublicationClaim(
        String eventId,
        OutboxEventType eventType,
        String attemptId,
        String payloadJson
) {
}
```

它像一张领取凭证：包含发送所需数据，也包含回写时要核对的标识。用 record 避免把整个可变的 OutboxEvent 交给 Job。

暂时只带回 JSON，不在领取事务里解析它。如果坏正文导致解析异常并回滚领取，就无法留下本次尝试。后续在事务外解析，并按失败规则登记结果。

## C 建立事务 Service

文件：`D:/Springboot/localhub/src/main/java/com/localhub/outbox/service/OutboxPublicationService.java`

下面以一个事务类说明分工。你已按项目结构写成 OutboxPublicationService 接口和 OutboxPublicationServiceImpl，实现已验证，无需改回单类。

```java title="OutboxPublicationService.java · 类结构"
package com.localhub.outbox.service;

import com.localhub.outbox.domain.OutboxEvent;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublicationClaim;
import com.localhub.outbox.mapper.OutboxEventMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

/** 管理Outbox发布领取和结果登记，不负责发送消息 */
@Service
public class OutboxPublicationService {

    private final OutboxEventMapper events;
    private final Clock clock;

    /**
     * 注入事件Mapper和项目已有的时间来源
     *
     * @param events Outbox事件数据访问对象
     * @param clock 可在测试中替换的时钟
     */
    public OutboxPublicationService(
            OutboxEventMapper events,
            Clock clock
    ) {
        this.events = events;
        this.clock = clock;
    }

    // 在这里加入领取、确认和UTC时间方法
}
```

本服务不注入 RabbitTemplate 或发送器。这样可以只测试数据库事务，不启动 RabbitMQ 发布。

## D 领取方法：成功后再读回正文

```java title="添加到Service类内 · claimForPublish()"
/**
 * 在同一事务中领取事件，并读回本次发送所需的数据
 *
 * @param eventId 候选事件ID
 * @param eventType 本次允许领取的事件类型
 * @param leaseSeconds 领取有效期的秒数，由调用方给定且必须为正数
 * @return 领到时返回领取凭证，未领到时返回Optional.empty()
 */
@Transactional(isolation = Isolation.READ_COMMITTED)
public Optional<OutboxPublicationClaim> claimForPublish(
        String eventId,
        OutboxEventType eventType,
        long leaseSeconds
) {
    if (eventId == null || eventId.isBlank() || eventType == null || leaseSeconds <= 0) {
        throw new IllegalArgumentException("发布领取参数不合法");
    }
    LocalDateTime now = utcNow();
    String attemptId = UUID.randomUUID().toString();
    int claimedRows = events.tryClaimForPublish(
            eventId,
            eventType,
            attemptId,
            now,
            now.plusSeconds(leaseSeconds)
    );
    if (claimedRows == 0) {
        return Optional.empty();
    }
    // 更新已持有该行的锁，在同一事务中读回正文
    OutboxEvent event = events.selectById(eventId);
    return Optional.of(new OutboxPublicationClaim(
            event.getId(),
            event.getEventType(),
            attemptId,
            event.getPayload()
    ));
}
```

**第一步：生成本次领取数据。** 现在才读 UTC 时间，不沿用扫描时的时间。原 eventId 不变，每次领取生成新的 attemptId。

**第二步：看更新行数。** 零行表示未取得领取权，所以返回空 Optional。按事件主键更新，成功只可能更新一行。数据库异常继续抛出，不伪装成未领到。

**第三步：读取数据。** 更新已经锁定这条事件，读回正文与领取写入在同一事务。这里用 BaseMapper 的 selectById，不必再额外写一条锁定查询。

Optional 表示“有领取结果”或“没有领取结果”。未来的 Job 遇到空值就跳过，不当成发送失败，也不能继续发消息。

leaseSeconds 只表达有效期长度，本轮不固定具体值。它和发送器的五秒确认等待不同，还要考虑连接、发送、等待和回写耗时。

## E 确认方法：带着同一份凭证回写

```java title="添加到Service类内 · 确认和时间方法"
/**
 * 在收到发布确认且没有退回后，尝试登记成功
 *
 * @param claim 本次发送使用的领取凭证
 * @return true表示已登记，false表示该尝试已不能回写
 */
@Transactional(isolation = Isolation.READ_COMMITTED)
public boolean confirmPublished(OutboxPublicationClaim claim) {
    return events.markPublishConfirmed(
            claim.eventId(),
            claim.eventType(),
            claim.attemptId(),
            utcNow()
    ) == 1;
}

/** 获取与数据库DATETIME(3)一致的UTC毫秒时间 */
private LocalDateTime utcNow() {
    return LocalDateTime.ofInstant(
            clock.instant().truncatedTo(ChronoUnit.MILLIS),
            ZoneOffset.UTC
    );
}
```

confirmPublished() 不需要解析正文。回写只使用事件 ID、类型和领取标识。返回 false 时说明没有匹配记录，不能强行改成 CONFIRMED。

例如 A 发完后才发现 B 已接手。A 的回写返回 false，Job 应放弃 A 的回写结果，不能再用一个无条件更新覆盖 B。

Clock 提供当前时刻，ZoneOffset.UTC 将时刻按 UTC 表达。截断到毫秒，与现有 Outbox 的 DATETIME(3) 保持一致。

## F 什么条件下，这才是两个短事务？

**未来的 Job 本身不加事务，并通过 Spring 注入的 Service 调用这两个公开方法。** 这样领取方法返回到 Job 时，领取事务已经提交。

默认 REQUIRED 在没有外层事务时新建事务。若 Job 包了一个外层事务，Service 可以加入其中。此时方法返回不代表外层事务已经提交。

已有发送器使用 Propagation.NEVER，会拒绝在数据库事务中发送。这个保护同样依赖 Spring 代理，不能手动 new 后绕开代理。

因此，代码顺序是“领取方法返回 → 调用发送器 → 调用确认方法”。不要在领取 Service 内发送，也不要在一个大事务里包住整个顺序。

### 真实 MySQL 验证结果

新增 OutboxPublicationServiceIT，五项全部通过。没有修改你的业务实现，测试数据已按 ID 清理，没有发送消息。

| 验证场景 | 观察到的结果 |
|---|---|
| 无外层事务，领取成功 | 返回后另一个事务可读到领取记录、正文和标识；时间按 UTC 毫秒保存 |
| 未到发布时间 | 返回空 Optional，没有记录领取次数 |
| 领取更新后读取正文失败 | 读回发生在 READ_COMMITTED 事务内，异常使整次领取回滚 |
| 到期接手后确认 | 旧标识返回 false，新标识成功；重复确认返回 false |
| 已有外层事务 | Service 返回不代表已提交，外层回滚会撤销领取 |

后续已补齐[发布失败退避与尝试耗尽处理](../html/outbox-publication-retry.html)，并接入发布 Job。

### 对照资料

- [Spring：REQUIRED 与外层事务](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/tx-propagation.html#tx-propagation-required)
- [Spring：事务代理与类内调用](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/annotations.html)
