---
title: 模型工具调用与 RabbitMQ 单活消费者
template: doc
lang: zh
file: tool-calls-and-single-active-consumer
---

一次模型响应里的工具调用数，是模型这一轮提出的任务数。消费者数量，是已向 RabbitMQ 注册的订阅数。单活决定其中有谁接消息。LocalHub 在同一热点场次只激活一个消费者，让业务结果和消费进度按日志顺序提交。

## A 先问这个数字限制谁

| 设置或动作 | 限制对象 | 用在哪一步 |
| --- | --- | --- |
| `parallel_tool_calls=False` | 一次模型响应里最多一条工具调用请求 | 模型生成 `tool_calls` |
| Python 逐个 `await` 或并发调度 | 工具实际同时执行的数量 | Python 收到 `tool_calls` 以后 |
| 普通队列的 `consumers-per-queue` | 每个应用实例为每条队列注册几个消费者 | Spring 启动监听容器时 |
| Stream 的 `singleActiveConsumer()` | 同一条 Stream、同一个消费组内同时有几个活跃消费者 | RabbitMQ 分配活跃资格时 |

## B 模型一次能列出几个工具请求

假设用户问「分别找羽毛球和乒乓球活动」。支持并行工具调用的模型可以在**一个响应**里提两次 `search_activities`，一次传「羽毛球」，另一次传「乒乓球」。只有一个工具定义也可能出现两次调用。两笔调用各有自己的 `id`，各自的结果用 `tool_call_id` 对应回去。

```flow LR
[一次模型响应] -> [查羽毛球] & [查乒乓球]
[查羽毛球] -> [羽毛球结果]
[查乒乓球] -> [乒乓球结果]
```

这是两份待执行的请求。Python 可以先完成一笔再做另一笔，也可以明确调度两笔同时执行。选 `True` 只是允许模型一次提出多个请求，实际执行方式由应用决定。

当前练习开关为 `False`。对于支持该参数的模型，一次响应可返回零条或一条工具调用。练习还在 Python 中检查 `len(first_reply.tool_calls) != 1`，再用 `[0]` 取出唯一一条。这对应一笔查询和一次结果回传。若改成 `True` 后真的收到两条，当前数量检查会报错。

[当前练习](../../../agent-learning/_21_activity_tool_call.py#L49) · [百炼 Function Calling](https://help.aliyun.com/zh/model-studio/qwen-function-calling) · [LangChain 工具调用](https://docs.langchain.com/oss/python/langchain/models#tool-calling)

## C 一条用户消息可以走多轮

假设用户问「先找羽毛球，再给我第一项的公开场次」。模型首轮提出搜索。工具返回的第一项 ID 假设是 `1663`，下一轮才有具体 ID 去提详情请求。第二个调用需要第一个结果，因此用两轮各一条调用就能完成。等模型给出最终回答，这一轮可以没有工具请求。

```flow LR
[模型提出搜索] -> [Python 查到活动 ID] -> [模型提出详情请求] -> [Python 查公开场次] -> [模型回答]
```

Hello-Agents 4.2.3 用 `while` 重复这段过程，把 `Action` 和 `Observation` 追加到历史。我们的第 21 号练习先固定演示一轮查工具和一轮总结。后续做多轮工具调用时，可以让第二次模型调用继续携带工具定义。

[Hello-Agents 第四章](https://github.com/datawhalechina/hello-agents/blob/main/docs/chapter4/%E7%AC%AC%E5%9B%9B%E7%AB%A0%20%E6%99%BA%E8%83%BD%E4%BD%93%E7%BB%8F%E5%85%B8%E8%8C%83%E5%BC%8F%E6%9E%84%E5%BB%BA.md) · [活动详情接口](../../../src/main/java/com/localhub/activity/controller/ActivityController.java#L48)

## D 普通候补队列的消费者可以增加

普通候补收到的是「某个场次可能有空位」的信号。当前配置有 `1` 条分配队列，监听器开启后，每个应用实例默认每队列建 `1` 个消费者。Spring 使用 Direct 容器，所以这里的 `concurrency` 就是每队列的消费者数。假设两个实例都开启监听，它们各建一个，同一条普通队列便可有两个消费者接消息。

`prefetch=1` 是每个消费者最多挂着一条未确认的投递。配四个消费者时，可以同时有四条投递在处理。数据库仍然检查能否分配名额。处理同一个事件时，服务在事务里锁住 Outbox 行，看到 `DONE` 就结束，不再重复分配。

死信归档是另一个监听器。当前 `local` 配置已经为死信队列设置每队列 `4` 个消费者。项目历史本地测试归档 480 条死信时，中位耗时由 6.55 秒降到 3.11 秒。这是该本地归档场景的结果。

[Direct 与 prefetch 配置](../../../src/main/resources/application.yml#L21) · [普通候补消费者](../../../src/main/java/com/localhub/messaging/consumer/WaitlistAllocationListener.java#L55) · [事务内检查事件](../../../src/main/java/com/localhub/waitlist/service/impl/WaitlistAllocationMessageServiceImpl.java#L47) · [Spring AMQP 4.1 并发说明](https://docs.spring.io/spring-amqp/reference/4.1/amqp/receiving-messages/async-annotation-driven/enable.html) · [RabbitMQ Prefetch](https://www.rabbitmq.com/docs/consumer-prefetch) · [死信归档实测](../markdown/waitlist-dlq-throughput.md)

## E 热点 Stream 的同组订阅只激活一个

LocalHub 用 `streamPrefix + 场次 ID` 生成 Stream 名。不同实例为同一条 Stream 使用同一个消费者名称 `localhub-hot-processor`。启用单活后，RabbitMQ 在这一组里只让一个订阅收消息，已注册的其他订阅可以在它掉线后接任。不同场次有各自的 Stream，可以分别有一个活跃消费者。

```flow LR
[热点场次 A] -> [场次 A 的 Stream] -> [A 组的当前活跃消费者]
[热点场次 B] -> [场次 B 的 Stream] -> [B 组的当前活跃消费者]
```

接任时，新消费者先在 MySQL 更新并取得 `consumerFence`，也就是本次消费的授权编号，再从 `processedOffset + 1` 继续。处理命令的事务会检查编号。旧消费者恢复后如果拿的是旧编号，会在开写前被拒绝。

`maxConsumersByConnection(1)` 限制的是每条客户端连接承载的消费者数。跨应用实例的单活来自上面的 Stream 名、消费者名称和 `singleActiveConsumer()`。

[连接与场次日志名](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L70) · [单活与接管回调](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L117) · [RabbitMQ Stream Java Client 1.13.1](https://rabbitmq.github.io/rabbitmq-stream-java-client/stable/htmlsingle/#_single_active_consumer)

## F 为什么同一场次要按顺序提交

`processedOffset` 是 MySQL 中这个场次已提交处理到的日志位置。消费事务先读这个值，遇到 `offset <= processedOffset` 就跳过。普通业务命令提交时，结果和消费位置在同一事务写入。假设当前进度是 `39`，后面有 `40`、`41` 两笔正常命令。

| 假设的执行方式 | 先提交的结果 | 后续会发生什么 |
| --- | --- | --- |
| 当前按日志顺序执行 | `40` 写完，进度变成 `40` | `41` 继续处理，进度变成 `41` |
| 假设允许两个工作者对同一场次乱序提交 | `41` 抢先写完，进度变成 `41` | 此时再处理 `40` 会命中跳过条件，`40` 的业务没执行 |

数据库行锁只保证同一时间由一笔事务修改该行。锁本身无法决定日志号更小的事务一定先拿到锁。当前方案让同一场次由一个活跃消费者顺序推进，遇到运行异常时在本条命令重试。这样一个进度值就能用于接管和跳过已处理的命令。增加同场次的订阅可以提供接管能力，增加不同场次的 Stream 可以提供并行能力。

[场次锁、授权编号和跳过条件](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L85) · [事务内写结果和消费位置](../../../src/main/java/com/localhub/hotreservation/service/impl/HotReservationProcessorImpl.java#L198) · [当前位置失败后重试](../../../src/main/java/com/localhub/hotreservation/messaging/RabbitHotCommandLog.java#L137)
