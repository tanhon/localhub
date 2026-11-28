---
title: LocalHub 怎样接住「第一场」
template: doc
lang: zh
---

第一次查询保存活动 ID 和场次顺序。第二次请求带回会话 ID，LangGraph 恢复这一份状态，Python 再用场次 ID 查最新时间。

## A 两次 HTTP 请求怎样接起来

```sequence
Swagger -> FastAPI: 搜索羽毛球，再查第一项活动的公开场次
FastAPI -> LangGraph: 生成 conversation_id，用它作为 thread_id
LangGraph -> 活动工具: 查搜索结果、详情和场次列表
活动工具 --> LangGraph: 活动 1663，场次 5601、5600、5602
LangGraph --> FastAPI: 保存检查点，返回回答和场次顺序
FastAPI --> Swagger: conversation_id、answer、session_ids
Swagger -> FastAPI: 原 conversation_id，那第一场几点结束？
FastAPI -> LangGraph: 相同 thread_id，新 message
LangGraph -> 活动工具: 重新查活动 1663 的详情
活动工具 --> LangGraph: 按场次 ID 5601 取当前结束时间
LangGraph --> Swagger: 第一场在 16:30 结束（实测）
```

## B 状态里保存什么

| 字段 | 谁写入 | 下次怎么用 |
|---|---|---|
| `conversation_id` | FastAPI 首次生成并返回 | 客户端带回，FastAPI 用它做 `thread_id` |
| `activity_id` | 查询成功后从 Java 详情取得 | 追问时用它重新请求活动详情 |
| `session_ids` | 按上次详情展示顺序写入图状态 | 取原顺序中的指定项，再按场次 ID 匹配本次详情 |

有历史时，`InMemorySaver` 按 `thread_id` 恢复状态。节点可以只返回新 `answer`，原 `session_ids` 仍保留。发起新活动查询时，节点用查询结果更新这两个字段。

用户问「第二场几点结束」时，解析得到序号 2。Python 列表从 0 开始，所以取 `session_ids[2 - 1]`。本次实测对应场次 5600，结束时间为 13:00。访问第四场或省略具体序号时，程序会提示用户补充。

## C 缺少或变更场次时

- 换会话 ID 或省略会话 ID 时，追问得到「请先查询一项活动」的提示。
- Java 返回的顺序变化时，仍按已保存的 ID 选择。已保存的那一场消失时，提示重新查询。
- `InMemorySaver` 把检查点存放在当前 Python 进程的内存中。进程重启后，用原 ID 请求也需要先查询。

## D 改成 SQLite 后怎样恢复

`_26` 和 `_25` 共用 `/chat` 路由和 `handle_turn()`。SQLite 版在 FastAPI 启动时打开数据库，使用 `AsyncSqliteSaver` 编译同一张图。退出 `lifespan` 时，`async with` 会关闭连接。

第一次查询后，检查点已写入 `activity_conversations.sqlite3`。重启后，新进程打开同一个文件。收到原 `conversation_id` 时，LangGraph 按 `thread_id` 取回 `activity_id` 和 `session_ids`。场次的时间仍由 Java 重新查询。

实测停止并另起 Uvicorn 进程后，原会话仍引用场次 `5601`，返回结束时间 `16:30`。看完整执行路径可以从 SQLite 版的 `lifespan` 和共用路由的 `conversation_graph.ainvoke()` 两处进入。

[SQLite 版启动代码](/D:/Springboot/localhub/agent-learning/_26_activity_persistent_conversation_api.py:15) · [FastAPI 生命周期文档](https://fastapi.tiangolo.com/advanced/events/)

[当前练习源码](/D:/Springboot/localhub/agent-learning/_25_activity_conversation_api.py:15) · [LangGraph 检查点文档](https://docs.langchain.com/oss/python/langgraph/persistence)
