---
template: doc
lang: zh
title: 用发布 Job 串起 Outbox 和 RabbitMQ
subtitle: 每条事件分别领取、发送、回写
file: outbox-publication-job
---

先写一个小批量的发布 Job。它只发布候补分配信号，默认关闭。现有预约与通知流程保持不变。

> 现状：发布 Job 已接入实际取消预约链路，当前顺序发送，配置默认不启动。站内通知已与候补发布分流。

## A 场次 100 的信号怎么发出去？

假设测试库有一条 `WAITLIST_CAPACITY_AVAILABLE` 事件。它的发布状态是 `READY`，正文是 `{"sessionId":100}`。

```flow
查候选ID -> 短事务领取: 更新为 PUBLISHING
短事务领取 -> 发送并等待确认: 领取事务已提交
发送并等待确认 -> 短事务回写: 通过本次领取标识写结果
```

候选查询只给 Job 一组 ID。`claimForPublish()` 才决定 Job 是否领到其中一条。如果有领取凭证，Job 用凭证里的正文构造消息，并把原事件 ID 作为消息身份。发送器正常返回后，Job 才登记 `CONFIRMED`。这表示发送确认且消息未被退回，消费者处理结果由后续流程记录。

## B 先定义 Outbox 正文

在 `com.localhub.outbox.payload` 下新建记录类。场次 ID 来自正文，事件 ID 来自数据库的事件主键。以后写入候补信号时也用这个类型。

```java title="WaitlistCapacityAvailablePayload.java · 新文件"
package com.localhub.outbox.payload;

/** 候补分配信号在 Outbox 中保存的业务数据 */
public record WaitlistCapacityAvailablePayload(Long sessionId) {
}
```

两次发送同一事件时，`eventId` 不变，方便消费者去重。`attemptId` 随每次领取而变，只用来校验数据库回写归属。

## C 每轮取一小批，每条用到时才领取

在 `com.localhub.outbox.job` 下新增类。下面三段 Java 依次放在同一个文件中。类由配置导入，不再加 `@Component`。

```java title="OutboxPublicationJob.java · 类头和依赖"
package com.localhub.outbox.job;

import com.localhub.messaging.message.WaitlistAllocationMessage;
import com.localhub.messaging.publisher.WaitlistAllocationPublisher;
import com.localhub.outbox.domain.OutboxEventType;
import com.localhub.outbox.domain.OutboxPublicationClaim;
import com.localhub.outbox.mapper.OutboxEventMapper;
import com.localhub.outbox.payload.WaitlistCapacityAvailablePayload;
import com.localhub.outbox.service.OutboxPublicationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/** 按批发布候补分配信号 */
public class OutboxPublicationJob {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublicationJob.class);
    private static final OutboxEventType TYPE = OutboxEventType.WAITLIST_CAPACITY_AVAILABLE;
    private static final int BATCH_SIZE = 5;
    private static final long LEASE_SECONDS = 30L;

    private final OutboxEventMapper events;
    private final OutboxPublicationService publication;
    private final WaitlistAllocationPublisher publisher;
    private final JsonMapper json;
    private final Clock clock;

    public OutboxPublicationJob(
            OutboxEventMapper events,
            OutboxPublicationService publication,
            WaitlistAllocationPublisher publisher,
            JsonMapper json,
            Clock clock
    ) {
```

```java title="OutboxPublicationJob.java · 构造器和扫描循环"
        this.events = events;
        this.publication = publication;
        this.publisher = publisher;
        this.json = json;
        this.clock = clock;
    }

    /** 本轮最多检查一批事件 */
    @Scheduled(
            initialDelayString = "${localhub.outbox.publication.interval-ms:5000}",
            fixedDelayString = "${localhub.outbox.publication.interval-ms:5000}"
    )
    public void run() {
        LocalDateTime now = LocalDateTime.ofInstant(
                clock.instant().truncatedTo(ChronoUnit.MILLIS),
                ZoneOffset.UTC
        );
        for (String eventId : events.selectPublishCandidateIds(TYPE, now, BATCH_SIZE)) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            try {
                publishOne(eventId);
            } catch (InterruptedException interrupted) {
                // 让正在关闭的调度任务退出，未写结果的领取按有效期恢复
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException databaseFailure) {
                // 领取或回写失败，不把数据库异常当作发送失败
                log.warn("Outbox发布状态操作失败，eventId={}，异常类型={}",
                        eventId, databaseFailure.getClass().getSimpleName());
            }
        }
    }
```

这里的 5、30 秒和 5 秒是学习用默认值。每轮最多检查 5 条，轮次结束后再等 5 秒。发送器的确认等待上限是 5 秒，但数据库与发送调用也可能耗时，所以不保证整轮在固定时间内结束。每条用到时才领取，避免排在后面的事件还没发就耗完有效期。

本步复用已有调度线程池。当前发布轮次是串行的，等 RabbitMQ 确认时会占用一个调度线程。先验通单条流程，之后再做独立的有界发布并发。

## D 发送失败与回写失败要分开

```java title="OutboxPublicationJob.java · 单条发送与回写"
    private void publishOne(String eventId) throws InterruptedException {
        var result = publication.claimForPublish(eventId, TYPE, LEASE_SECONDS);
        if (result.isEmpty()) {
            return;
        }
        OutboxPublicationClaim claim = result.orElseThrow();

        try {
            WaitlistCapacityAvailablePayload payload = json.readValue(
                    claim.payloadJson(),
                    WaitlistCapacityAvailablePayload.class
            );
            if (payload == null) {
                throw new IllegalArgumentException("候补分配事件缺少正文");
            }
            publisher.publish(new WaitlistAllocationMessage(
                    claim.eventId(),
                    payload.sessionId()
            ));
        } catch (RuntimeException failure) {
            // 只有构造或发送异常才进入发布退避
            if (!publication.recordPublishFailure(claim, failure)) {
                log.debug("本次领取已不能登记失败，eventId={}", claim.eventId());
            }
            return;
        }

        // 确认回写在发送的 catch 外，避免把回写失败误判为发送失败
        if (!publication.confirmPublished(claim)) {
            log.debug("本次领取已不能登记确认，eventId={}", claim.eventId());
        }
    }
}
```

| 用同一条事件举例 | Job 的动作 |
|---|---|
| 没领到 | 跳过。若已耗尽且到期，Service 已负责收尾 |
| 发送器抛运行时异常 | 按领取标识写回 `READY` 或 `DEAD` |
| 发送成功，但写 `CONFIRMED` 时数据库报错 | 记日志，交给下轮检查。若写入未提交，则由领取到期机制恢复，重发时仍用原事件 ID |
| 等待确认时被中断 | 恢复线程中断标记，结束本轮；未回写的领取按有效期恢复 |

`run()` 和 `publishOne()` 都不加 `@Transactional`。调用注入的 Service 时，领取事务提交后才返回凭证。发送器要求调用时没有事务，因此等待确认不会占着 Outbox 行锁。

## E 用两个开关控制 Job

在 `com.localhub.outbox.config` 下添加配置，写法与本地通知 Job 一致。RabbitMQ 开关和发布开关同时为 `true`，才注册新的 Job。

```java title="OutboxPublicationSchedulingConfiguration.java · 新文件"
package com.localhub.outbox.config;

import com.localhub.outbox.job.OutboxPublicationJob;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 单独控制候补信号发布 Job 的注册 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Import(OutboxPublicationJob.class)
@ConditionalOnProperty(
        prefix = "localhub",
        name = {"messaging.rabbitmq.enabled", "outbox.publication.enabled"},
        havingValue = "true"
)
public class OutboxPublicationSchedulingConfiguration {
}
```

不设置 `localhub.outbox.publication.enabled` 时，Job 不会注册。测试时单独打开这个开关，日常运行配置先不启用。

## F 已验证的内容与下一轮验收

本轮发布 Mapper 与 Service 的真实 MySQL 测试共 15 项通过。新增 4 项覆盖退避边界、第 5 次发送失败、最后一次领取到期，以及旧凭证不能登记失败。

发布 Job 的 10 项复测全部通过。真实 MySQL 与 RabbitMQ 测试确认了事件 ID 随消息到达隔离队列，发布状态回写为 `CONFIRMED`。单元测试模拟了等待确认中断，验证本轮退出，不登记发送失败，也不再领取下一条。

### 中断后，谁来继续？

假设 Job 领取了事件 E1，领取有效期为 30 秒。消息发出后，等待 RabbitMQ 确认的线程被中断。

```flow
等待确认时中断 -> 本轮结束: 恢复线程的中断标记
本轮结束 -> 后续轮次扫描: 从数据库重新查候选
后续轮次扫描 -> 领取有效期已到: 事件重新符合扫描条件
领取有效期已到 -> 新尝试或停止: 由剩余领取次数决定
```

本轮 `run()` 执行 `return` 后不会从中断位置接着运行。捕获异常的代码只负责恢复中断标记并退出。它没有把 E1 改回 `READY`。E1 的领取已提交，所以数据库仍保存 `PUBLISHING` 和领取截止时间。

如果调度还在运行，Spring 会按固定延迟再调用一次 `run()`，默认从本轮结束后等 5 秒。若应用因关停而中断，则等应用重启且 Job 开关开启后重新扫描。两种情况都用同一套数据库查询。

领取到期不会立刻触发一次执行。后续扫描选中 E1 后，仍有次数就用新的 `attemptId` 领取；次数耗尽则标记 `DEAD`。同一轮尚未领取的候选不受影响，下轮仍可被选中。

中断只是停止等待，不能撤回已经发出的消息。重发 E1 时沿用原来的 `eventId`，供后续业务消费者去重。

接入真实取消预约前，旧通知扫描已改为只接收本地通知类型。当前 `WAITLIST_CAPACITY_AVAILABLE` 由发布 Job 处理，不能交给通知扫描。

[Spring Framework：固定延迟调度](https://docs.spring.io/spring-framework/reference/integration/scheduling.html#scheduling-annotation-support-scheduled) · [Spring Boot：配置属性条件](https://docs.spring.io/spring-boot/reference/features/developing-auto-configuration.html#features.developing-auto-configuration.condition-annotations.property-conditions)

## G 能连上 RabbitMQ，不等于预约业务已经用上

| 层级 | 当前情况 |
|---|---|
| RabbitMQ 连接 | 集成测试已连上本机 RabbitMQ，隔离队列收到了 Job 发出的测试消息 |
| 日常调度 | RabbitMQ 在 local 配置中已开启；发布 Job 还需要单独开启 |
| 预约与候补 | 取消预约还不写候补分配事件，项目也还没有监听该队列的业务消费者 |

一次发送需要两个不同的数据：用 `claim.payloadJson()` 读出场次 ID，用 `claim.eventId()` 标识事件。举例来说，场次 100 的两次名额释放都可以存 `{"sessionId":100}`。它们属于两条不同事件，不能用相同的正文充当消息 ID。
