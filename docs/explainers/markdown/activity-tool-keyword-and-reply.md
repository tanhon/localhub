---
title: 活动查询的 keyword 从哪来
template: doc
lang: zh
---

模型每次生成新的 `args.keyword`。Python 执行这次调用，再把「查了什么、查到什么」交回模型。

## A 第一笔查询怎样到达 Java

`bind_tools` 把 `search_activities` 的定义发给模型。函数签名说明它接收一个名为 `keyword` 的字符串。完整用户问题放在 `HumanMessage` 里。

下面是一种可能的首轮响应。`reply` 是 `AIMessage`，它的 `tool_calls` 是列表，列表里的每项是一笔调用请求。

```python
[
    {
        "name": "search_activities",
        "args": {"keyword": "羽毛球"},
        "id": "call_1",
        "type": "tool_call",
    }
]
```

`name` 指定工具。`args` 是模型填好的参数。`id` 标识这一次调用，结果消息用 `tool_call_id` 与它对应。`type` 标记这个字典是工具调用。

第 59 行遍历本轮的所有调用。第 64 行把当前调用字典交给工具。LangChain 取出 `args`，把「羽毛球」传给函数形参 `keyword`。第 20 行再把这个值放进 Java 请求的查询参数。

## B 同一轮怎样查询多个关键词

```sequence
Python -> 模型: 原问题与工具定义
模型 --> Python: call_1 查羽毛球，call_2 查足球
Python -> Java: keyword=羽毛球
Java --> Python: 羽毛球查询结果
Python -> Java: keyword=足球
Java --> Python: 足球查询结果
Python -> 模型: 原问题、两笔调用和对应的两份结果
模型 --> Python: 汇总回答（以两类活动为例）
```

第 58 行把本轮的 `reply` 追加一次。内层循环把每笔查询结果依次追加到 `messages`。第 68 行等本轮全部查询结束后再请求模型，并用最新的 `AIMessage` 替换 `reply`。

`parallel_tool_calls=True` 允许模型在一次响应中提出多笔调用。实际有几笔由模型决定。如果模型只提出一部分查询，提示词会引导它在收到结果后继续查剩余类别。

## C 两处 if 检查的是同一件事

`not reply.tool_calls` 在列表为空时为 `True`，在列表有元素时为 `False`。它只检查本次响应里有没有调用请求。`reply.content` 存模型生成的正文。Java 查到的数据在 `tool_reply.content` 里。

| 检查位置 | 列表为空时 | 列表有调用时 |
|---|---|---|
| 第 53 行，第一次请求模型之后 | 抛出 `RuntimeError`。练习要求先调用至少一次查询工具 | 进入循环处理本轮的调用 |
| 第 69 行，执行工具并重新请求模型之后 | 打印 `reply.content` 并结束，脚本把这轮当作最终回答 | 有轮次可用时，继续处理新一轮的调用 |

查询结果里的 `records=[]` 表示 Java 查过但没有匹配。此时已有一条工具结果，程序仍会把它交回模型。`reply.tool_calls=[]` 表示这次模型响应没有提出下一笔调用。

## D 模型轮数和查询笔数

当前入口传入「羽毛球、足球、篮球、乒乓球」四类活动。实测百炼首轮提出四笔，Python 逐笔请求 Java，第二次模型响应完成汇总。羽毛球命中 15 条，返回首页 3 条。其余三个关键词各命中 0 条。

外层 `range(1, 5)` 允许执行四轮工具调用。每轮可以包含多笔。如果第四轮结果交回后模型还提出调用，脚本会抛出第 73 行的异常。模型提前给出正文时，脚本会根据空调用列表结束。

调试时，在第 53 行暂停。在调试控制台输入 `len(reply.tool_calls)`，观察首轮收到几笔调用。暂停在第 64 行时，用 `tool_call["args"]["keyword"]` 查看当前要提交给 Java 的词。

[练习源码](/D:/Springboot/localhub/agent-learning/_21_activity_tool_call.py:42) · [LangChain 消息对象](https://docs.langchain.com/oss/python/langchain/messages#ai-message) · [LangChain 工具执行循环](https://docs.langchain.com/oss/python/langchain/models#tool-calling)
