---
title: Outbox 发布接入第一步：保存发布进度
subtitle: 先升级表结构，再实现领取和回写，不改变现有通知处理
file: outbox-publication-schema
template: doc
lang: zh
---

> 现状：发布状态和领取字段已纳入现有 schema。文中 ALTER 为旧库迁移示例，不用于已升级的数据库。

## A 先看取消预约之后，要记录什么？

假设 A 取消场次 100 的预约。以后，取消事务会恢复名额，并保存一条“场次 100 可能有空位”的事件。

```flow LR
取消预约事务 -> Outbox待发布事件: 恢复名额和保存事件一起提交
Outbox待发布事件 -> 发布任务: 短事务领取
发布任务 -> RabbitMQ: 事务外发送
RabbitMQ -> 记录发布结果: Confirm与Return
```

本轮只更新初始化表结构，不实现图中的领取、发送调度或消费。现有取消预约、候补轮询和通知处理保持原样。

## B 为什么增加一组字段，而不是改现有 status？

当前 status 记录现有业务处理进度，例如通知是否已经生成。发布状态回答另一个问题：事件是否已经成功发布给 RabbitMQ？

**旧通知的 status 不变，新增 publish_status 单独记录发布阶段。** 老记录在新字段上默认 NULL，不会自动变成待发布任务。

| publish_status | 含义 |
|---|---|
| NULL | 未纳入 RabbitMQ 发布流程，现有本地通知使用此值 |
| READY | 等待领取；失败后也可回到此状态，等待下次重试时间 |
| PUBLISHING | 已领取，暂由这一次尝试负责；过期后允许接手 |
| CONFIRMED | 已登记发布成功；不表示候补转正已完成 |
| DEAD | 停止自动发布，等待人工判断；不证明消息从未送达 |

本阶段每条 MQ 事件只跟踪一个发布结果，直接扩展 outbox_event 可以复用原事件正文。如果以后同一事件需要独立跟踪两个发布结果，再评估独立发布任务表。

多个消费者队列并不一定要求一条事件写多个发布状态。一条消息发布给交换机后，可以按绑定路由到多个队列。

## C 其他字段各解决什么问题？

| 字段 | 何时使用 |
|---|---|
| publish_attempt_id | 领取时生成新标识；回写时核对，拒绝旧尝试覆盖新结果 |
| publish_lease_until | 领取时计算有效期；进程崩溃后，后续任务可以接手 |
| next_publish_at | READY 事件何时可以再次领取；普通失败用它安排退避 |
| publish_attempt_count | 领取成功时加一，包含领取后还未实际发送就崩溃的情况 |
| publish_last_error | 保存最近一次发布失败摘要，与通知处理失败分开 |

两个时间字段沿用项目的 DATETIME(3) 与 UTC 约定。领取次数和实际发送次数不同，后面设置重试上限时要按这个定义处理。

两个索引分别服务“找已到重试时间的 READY”和“找已到期的 PUBLISHING”。状态约束只限制合法状态值，不能替代后续的条件更新和事务。

后面实现领取时，更新成功的一方才可以发送。字段本身不会自动排他，也不会自动恢复卡住的事件。

## D 已有数据库：只执行这一次增量修改

项目里的 `D:/Springboot/localhub/src/main/resources/db/mysql/schema.sql` 已更新，供新建库使用。**下面的迁移没有替你执行。**

在 IDEA 的数据库控制台中，先确认当前库是 LocalHub 使用的库，再查看字段是否已经存在：

```sql title="迁移前确认 · 只读"
SELECT DATABASE();
SHOW COLUMNS FROM outbox_event LIKE 'publish_status';
```

确认连接到本地 LocalHub 库。第二条没有结果时，执行下面的增量 SQL。不要重新执行整份建表文件。

```sql title="现有数据库 · 仅执行一次"
ALTER TABLE outbox_event
    ADD COLUMN publish_status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NULL DEFAULT NULL
        COMMENT 'NULL不经MQ发布，READY待发布，PUBLISHING发布中，CONFIRMED已确认，DEAD停止自动发布',
    ADD COLUMN publish_attempt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL
        COMMENT '当前发布领取标识，每次重新领取时更新',
    ADD COLUMN publish_lease_until DATETIME(3) NULL
        COMMENT '当前发布领取的到期时间，按UTC保存',
    ADD COLUMN next_publish_at DATETIME(3) NULL
        COMMENT '下一次允许领取待发布事件的时间，按UTC保存',
    ADD COLUMN publish_attempt_count INT UNSIGNED NOT NULL DEFAULT 0
        COMMENT '发布领取次数，包含领取后未实际发送的尝试',
    ADD COLUMN publish_last_error VARCHAR(1000) NULL
        COMMENT '最近一次发布失败摘要，不保存敏感信息',
    ADD INDEX idx_outbox_publish_ready
        (publish_status, next_publish_at, id),
    ADD INDEX idx_outbox_publish_lease
        (publish_status, publish_lease_until, id),
    ADD CONSTRAINT chk_outbox_event_publish_status
        CHECK (publish_status IS NULL OR publish_status IN ('READY', 'PUBLISHING', 'CONFIRMED', 'DEAD'));
```

执行后，运行 `SHOW CREATE TABLE outbox_event;`，确认六个字段、两个索引和发布状态约束都存在。旧数据的 publish_status 保持 NULL，领取次数默认是 0，无需把历史通知批量改成 READY。

若字段已存在，先核对定义，不要重复执行 ALTER。表结构修改请在本地开发库操作；本页没有验证线上变更耗时。

## E 多线程和多队列怎么接着推进？

先把单条事件的登记、领取、发送、回写跑通，再扩展并发。这样出问题时，可以分清是状态转换错误，还是工作线程竞争造成的。

1. 升级表后，补发布状态枚举和 Java 字段映射。
2. 编写领取与回写条件 SQL，验证同一事件只能被一个尝试成功领取。
3. 跑通名额释放事件的单发送任务，并接入候补消费者。
4. 扩展有界多线程发布，按候补分配、站内通知分队列消费。

多线程与多队列已记录为后续要实现的业务能力。验收看是否能并发领取、独立消费、到期接手和避免重复写入，不以吞吐量或延迟压测作为当前目标。

队列分开可以隔离各自的消费线程，但 MySQL 仍是共享资源。不能仅靠分队列保证所有业务互不影响。

### 对照资料

- [MySQL：ALTER TABLE](https://dev.mysql.com/doc/refman/8.4/en/alter-table.html)
- [MySQL：CHECK 约束](https://dev.mysql.com/doc/refman/8.4/en/create-table-check-constraints.html)
