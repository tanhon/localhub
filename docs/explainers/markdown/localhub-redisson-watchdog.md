---
title: LocalHub 需要 Redisson 和看门狗吗
lang: zh
template: doc
---

## A 当前判断

LocalHub 当前的 Redis 功能可以阶段性收尾。已有 JWT 撤销、公开分类缓存、活动详情缓存和预热，以及热点预约预占与结算。现有业务无需引入 Redisson，也无需给 Redis 租约加自动续期。

| 场景 | 当前的并发控制 |
| --- | --- |
| JWT 撤销 | Redis 记录令牌撤销状态，TTL 对应令牌剩余有效期。 |
| 公开分类 | 管理操作提交后推进版本并删缓存。Lua 核对版本，阻止旧查询回填。 |
| 热点活动详情 | Redis 用短租约控制谁能回填。Lua 核对令牌和剩余时间再发布。 |
| 热点场次预约 | Lua 原子预占。RabbitMQ Stream 按场次有序处理，MySQL 事务提交订单、名额与消费进度。 |

## B 活动详情为什么使用固定租约

服务器 A 发现热点快照缺失时，先用 `SET NX PX` 领取 5 秒租约，再查 MySQL。服务器 B 没抢到租约时，等 25 ms 再读缓存。仍未命中，B 可以查库返回，由有租约的实例负责回填。

假设 A 查到了旧数据，管理员随后修改活动并提交。失效脚本删除快照和租约。A 晚些时候发布时，Lua 核对令牌，旧结果写不回 Redis。租约超时也会挡住 A 的晚到回填。现有快照 TTL 取自租约剩余时间，一起限制这份页面数据的有效期。[详情快照 Service](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailSnapshotImpl.java) · [发布脚本](../../../src/main/resources/lua/publish-public-activity-detail-snapshot.lua) · [失效脚本](../../../src/main/resources/lua/evict-public-activity-detail-snapshot.lua)

## C 看门狗什么时候有用

看门狗是 Redisson 客户端的锁续期机制。以 `RLock` 为例，使用 `lock()` 加锁时，默认的续期超时是 30 秒。持锁期间客户端定期续期，正常结束时由持锁线程解锁。

客户端崩溃或续期失败时，锁在最后一次成功续期对应的有效期结束后过期。显式指定正值 `leaseTime` 时，使用固定租期。[Redisson 锁文档](https://redisson.pro/docs/data-and-services/locks-and-synchronizers/#lock)

看门狗适合确有跨实例互斥需求、正常执行时长又会超过固定租约的工作。比如同一活动的批处理需要单实例执行，耗时随数据量波动。缓存回填采用固定有效期。热点预约的订单结果依靠 MySQL 提交、日志顺序和消费代次校验。

遇到长暂停或网络故障，锁仍可能过期。若旧实例之后恢复并尝试写入，写入方仍要校验版本、代次或幂等条件。[Redisson 锁可靠性说明](https://redisson.pro/docs/data-and-services/locks-and-synchronizers/#lock-reliability-and-fencing)

## D 当前的验收边界

目前已有三节点 Redis Cluster 的集成测试和热点预约并发对照。本地 Redis 脚本使用三个主节点，副本数为零。要验收 Redis 主节点故障后的自动接管，需要带副本的拓扑。[本地集群脚本](../../../scripts/start-local-redis-cluster.ps1) · [热点预约压测报告（Markdown）](../markdown/hot-reservation-load-tuning.md)
