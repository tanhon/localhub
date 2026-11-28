---
template: doc
lang: zh
title: 一致性哈希适合 LocalHub 吗
subtitle: 同场次进同一队列，不等于同场次按消息顺序完成
file: waitlist-consistent-hash
---

固定三条主队列时，现有取模已经能稳定分流。若以后经常增减队列，一致性哈希的优势才更明显：让更少的场次换队列。

> 文中的三条队列是历史对照。当前代码仍使用 Java 取模路由，仓库默认一个主分区，未启用一致性哈希交换器。

## A 两种方式都能让同场次进同一队列

```flow LR
场次 100 的事件 -> Java 取模: 当前方案
Java 取模 -> Direct 交换器: waitlist.allocate.1
Direct 交换器 -> 队列 .1: 绑定精确匹配
场次 100 的事件 -> 一致性哈希交换器: 候选方案，以 100 为路由键
一致性哈希交换器 -> 哈希选中的队列: 当前映射不变时稳定
```

哈希应使用场次 ID，而非每条消息的事件 ID。事件 ID 不同的两条消息，也可能都在处理场次 100。哈希选中的队列不一定叫 `.1`。[RabbitMQ：一致性哈希插件](https://github.com/rabbitmq/rabbitmq-server/blob/main/deps/rabbitmq_consistent_hash_exchange/README.md)

## B 一致性哈希主要解决队列变化

| 场次 ID | 当前取模：3 条队列 | 改用取模：4 条队列 |
| --- | --- | --- |
| 97 | `.1` | `.1` |
| 100 | `.1` | 编号 `0`（原队列） |
| 103 | `.1` | `.3` |

一致性哈希会减少增减队列时的重新映射。它仍会让部分键改走新路径。旧消息不会因修改绑定自动搬家。需要顺序的业务，切换时仍要协调旧队列中的积压。[RabbitMQ：两种哈希交换器的比较](https://www.rabbitmq.com/docs/modulus-hash-exchange)

RabbitMQ 的一致性哈希插件在节点重启时重建哈希环。同一个键也可能改投其他队列。若只想让 Broker 负责分流，并长期固定队列，内置 `x-modulus-hash` 更值得先比较。[插件的重启说明](https://github.com/rabbitmq/rabbitmq-server/blob/main/deps/rabbitmq_consistent_hash_exchange/README.md#node-restart-effects)

## C 队列顺序和候补顺序是两回事

本地每条主队列有两个消费者。即使消息 A 比 B 先入队，B 也可能先拿到场次锁。消息是「检查这个场次有没有名额」的信号。实际发给谁，由 MySQL 锁住场次后选候补队首。[RabbitMQ：消息顺序](https://www.rabbitmq.com/docs/queues#message-ordering)

如果未来要求消息严格按到达顺序执行，可以研究每队列单活消费者。还要明确重试时后续消息是否等待。当前候补业务不需要为了顺序更换交换器。要缩短用户等待，优先优化已经测出的 Outbox 扫描等待。
