---
title: 热点预约暂停屏障故障验证
lang: zh
template: doc
---

## A 屏障发出时仍有 128 条待发

同一场次的 128 个申请都收到 `UNKNOWN`。首条暂停屏障写到 Stream 的 offset 24 时，Redis 待发布集合仍有 128 个申请号。屏障后的 128 条预约消息中，**104 条是首次入日志，24 条是重复投递**。MySQL 最终保存 24 笔订单和 128 条申请结果。[验证代码](../../../src/test/java/com/localhub/hotreservation/HotReservationIT.java#L614)

| 用户申请 | 数量 | 最终结果 | 从提交到首次查到结果 | 发布恢复后最晚查到 |
| --- | ---: | --- | ---: | ---: |
| 屏障前已经入日志，确认未交给调用方 | 24 | 成功，重复投递没有重复建单 | 9.73–10.34 秒，P95 10.34 秒 | 1.88 秒 |
| 屏障后才首次入日志 | 104 | 失败，原因是「申请所属代次已停止受理」 | 10.34–12.28 秒，P95 12.28 秒 | 3.82 秒 |

重复的 24 条消息仍会进入消费者，并查询申请结果、推进消费位置。104 条首次入日志的消息各自产生一条失败记录。它们写入时也已经过了 5 秒发送窗口，调整排空条件后仍应保留期限校验。[去重、状态与期限判断](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L117)

## B 场次恢复后，原申请可能失去查询依据

另用一笔申请验证管理员看到 `PAUSED` 后立即恢复的情况。恢复前，Redis 仍保存该申请，查询为 `UNKNOWN`。恢复使代次从 1 变成 2。新代次清空旧键，MySQL 里也没有申请结果。随后恢复发布并执行维护，原申请仍显示「尚未找到结果，请使用原申请号重试」。[验证代码](../../../src/test/java/com/localhub/hotreservation/HotReservationIT.java#L745) · [换代初始化脚本](../../../src/main/resources/lua/hot-reservation-initialize.lua)

这条路径比多消费一份重复消息更值得修。管理员看到 `PAUSED` 后可以合法恢复场次，而原申请随旧键被清除。用户保留原申请号，也无法查到这次提交的确定结论。[暂停与恢复接口说明](../../../README.md)

## C 建议修改什么

正常暂停和停用场次时，关闭新申请后等待 Redis 待发布申请处理完，再发送屏障。维护每轮只取 100 条，因此屏障条件需要检查整个待发布集合。入日志已确认的申请可以从集合移除。消费者已有持久结果时，也可以通过 Redis 结算移除。

屏障随后确认消费者已处理更早的日志位置。发布持续异常时，管理端显示排空中及待发数量，管理员据此判断能否恢复场次。[当前维护流程](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java#L377)

Redis 数据缺失时，恢复语义以已经进入持久日志的申请为准。待发布集合缺失时走故障恢复流程，正常排空时检查待发数量是否为零。原申请在发送期限后入日志时仍应得到可查询的失败终态。迟到的重复消息继续靠申请号幂等处理。

## D 实验口径与复跑

使用隔离 MySQL 副本、三主节点 Redis Cluster 和三节点 RabbitMQ Stream。故障注入在应用的发布调用边界，24 条真实写入日志且隐藏确认，其余 104 条先只登记到 Redis。测试暂缓首条消息消费，确保屏障后的补发能遇到重复投递。恢复发布后允许真实发布和消费。耗时包含注入的确认等待、屏障等待及轮询时间，属于一次有控制的故障实验。

```powershell
python scripts/run-hot-reservation-tests.py --barrier-probe
```

结果保存在 `target/hot-reservation-barrier-probe.json`，记录发布时的 Redis 待发数、屏障后的不同申请号、重复消息和查询耗时。
