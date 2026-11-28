---
title: LocalHub 何时使用 TransactionTemplate
template: doc
lang: zh
---

整个公开方法都在事务里，且只需要一次整体提交或回滚时，`@Transactional` 通常就够了。热点预约还用了类内共享入口、方法内分段和保存点，这三种用法需要分别看。

## A 两种方式在哪里进入事务

```flow LR
其他 Bean -> Spring 代理 -> 注解方法
当前方法 -> TransactionTemplate -> 事务回调
```

默认代理模式下，外部调用经过代理时，Spring 按注解配置进入事务。模板在执行到 `execute` 时向事务管理器请求事务。两种方式默认都使用 `REQUIRED`，有事务便加入，无事务才新建。

[Spring 注解事务](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/annotations.html) · [Spring 编程式事务](https://docs.spring.io/spring-framework/reference/data-access/transaction/programmatic.html)

## B claim 的整个方法都可以用注解表达

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=54-68
```

RabbitMQ 消费者激活时，通过注入的 `processor` 调用 `claim()`。两条 SQL 都在同一段回调内，且没有用到 `status`。保留 `READ_COMMITTED` 和事务管理器时，可以改成 `@Transactional`，直接在方法里写这两条操作。

## C beginPause 是同一个类里的共享事务入口

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=253-280
```

管理员从 `pause()` 进入。维护任务从 `tickSession()` 进入。两条路径都直接调用私有的 `beginPause()`，模板在这里开启或加入事务。默认代理模式下，在私有方法上加注解无法拦截这类调用。只给 `pause()` 加注解会漏掉维护路径。

## D resume 在方法中间结束当前事务块

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=286-303
```

`resume()` 先锁场次、复查状态、推进代次。正常入口没有外层事务时，这段提交后才执行 `warmup(id)`。整段使用一个方法级注解，会把事务边界延伸到预热之后。

活动详情快照也只给回源代码加事务。Redis 缓存命中可以提前返回。参见 `PublicActivityDetailSnapshotImpl.getOrLoad()`。

## E process 用保存点保留失败结果

```flow LR
锁定并校验场次 -> 创建保存点 -> 执行业务
执行业务 -> 写结果并推进消费位置: 成功
执行业务 -> 回到保存点: 可记录的业务失败
回到保存点 -> 写结果并推进消费位置: FAILED
```

回到保存点会撤销保存点之后的数据库改动。外层事务继续，消费者写入失败结果和消费位置。服务端错误则抛出，由外层事务回滚，交给后续重试。

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=175-207
```

单独加 `@Transactional` 无法表达局部回滚。若改用注解，仍需通过事务状态管理保存点，或另外设计事务边界。

## F 判断时先看这三点

| 问题 | 项目例子 |
| --- | --- |
| 调用会经过 Spring 代理吗？ | `claim()` 会经过。类内调用 `beginPause()` 走模板 |
| 事务是否覆盖完整方法？ | `resume()` 只包住推进代次的那段 |
| 是否要在事务里回滚一部分后继续？ | `process()` 需要保存点 |

这些事务管理的是 MySQL 操作。代码在事务里调用 Redis 或 RabbitMQ 时，MySQL 回滚无法撤销它们已经完成的写入。
