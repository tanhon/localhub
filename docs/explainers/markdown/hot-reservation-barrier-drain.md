---
title: 热点预约的屏障怎样结束排空
template: doc
lang: zh
---

消费者处理到有效屏障时，结束的是该场次 Stream 中屏障之前的处理阶段。Redis 仍可能留有待补发命令或待结算记录。

## A 关闭准入后，后台还在处理

```flow LR
关闭 Redis 新申请准入 -> 写入排空状态与 barrierAfter
写入排空状态与 barrierAfter -> 维护任务补发与结算
维护任务补发与结算 -> 到时尝试发布屏障
到时尝试发布屏障 -> 消费者处理前置消息
消费者处理前置消息 -> 消费者处理有效屏障
```

正常暂停先关闭 Redis 新申请准入。然后生成屏障 ID，记录最早发送时间。默认发布窗口为 5 秒，代码再加 1 秒。这个时间用于发送屏障，实际状态转换还取决于后台任务和消费者进度。

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=275-281
```

## B 维护任务检查时间就尝试发屏障

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationLifecycleImpl.java lines=376-413
```

`tickSession()` 先尝试补发一批命令，并同步一批业务结果。每次读取待发布集合时最多取 100 条。即使还有待发布记录，排空状态满足时间条件时也会尝试发布屏障。

## C 消费者按 Stream 位置抵达屏障

想象同一个场次的消息顺序是 `A → B → 屏障 → C`。消费者先处理 A 和 B。前面的消息遇到可重试异常时，当前回调会重试。消费者接管后，从数据库已提交位置的下一条继续。

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=85-114
```

屏障 ID 必须匹配本轮。消息块时间必须达到 `barrierAfter`。满足条件时，消费者更新排空状态和消费位置，并一起提交到 MySQL。

## D 屏障后补发的旧请求怎么办

C 可能是暂停前已在 Redis 登记、后来才补发的命令。消费者遇到它时，若该场次已经暂停或代次已变，尚无结果的旧申请会被拒绝。即便仍处于排空中，超过原发布期限的请求也会被拒绝。

```java src=src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java lines=116-147
```

正常进入 `PAUSED` 后，维护任务仍可补发或结算。故障恢复或移除则可能进入重建或清理分支。因此，屏障表明 Stream 前缀处理完毕。每笔 Redis 待发申请最终都有 MySQL 结果，需要额外的保证。
