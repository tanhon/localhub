---
title: LocalHub 的公开分类列表缓存
template: doc
lang: zh
---

## A 公开分类列表先查 Redis

`GET /api/categories` 先从 Redis 读取启用分类列表。首次读取或键到期时，应用查询 MySQL。只有查询前后版本一致，才把公开 DTO 列表写入 `localhub:cache:categories`，TTL 为 10 分钟。

活动分类通常很少修改。10 分钟 TTL 可以减少低频访问时的重复回源。分类更新依靠提交后推进版本并删键。

分类数据由 MySQL 保存。管理端分类查询和活动发布时的分类校验继续走各自的数据库查询。

## B 首次访问与缓存命中

```sequence num
客户端 -> 分类服务: GET /api/categories
分类服务 -> Redis: MGET 列表与版本
Redis --> 分类服务: 列表不存在，版本为 7
分类服务 -> MySQL: 查询启用分类，按排序值和 ID 排序
MySQL --> 分类服务: 分类记录
分类服务 -> Redis: 版本仍为 7 时回填，TTL 为 10 分钟
分类服务 --> 客户端: 返回分类列表
客户端 -> 分类服务: 再次访问
分类服务 -> Redis: MGET 列表与版本
Redis --> 分类服务: 命中
分类服务 --> 客户端: 返回同一结构的列表
```

`ActivityCategoryServiceImpl.listEnabledCategories()` 把查询方法交给 `PublicCategoryCache.getOrLoad()`。只有需要查数据库时才调用该方法。空列表存成 `[]`，也算命中。

## C 管理员修改分类后

新增、修改、停用各自在事务中写 MySQL。提交后，`evictAfterCommit()` 注册的回调会执行 Lua 脚本。脚本推进版本并删除旧列表。回滚时跳过这个回调。

版本保存在 `{localhub:cache:categories}:version`。括号内的标签等于列表键全名，让两键在 Cluster 中同槽。版本键不设 TTL，列表过期后仍可用它识别期间发生的变更。

```sequence num
请求 A -> Redis: 未命中，读取版本 7
请求 A -> MySQL: 查询到含「桌游」的列表
管理员 -> MySQL: 提交停用「桌游」
管理员 -> Redis: 原子地推进版本到 8 并删键
请求 A -> Redis: 尝试按版本 7 回填
Redis --> 请求 A: 版本已变，拒绝写入
请求 B -> MySQL: 缓存未命中，读取最新列表
```

版本校验与写入在同一个 Lua 脚本内执行，提交后的失效脚本无法插在中间。A 仍可返回它已经查到的结果。B 会拿到停用后的列表。

若失效脚本执行失败，数据库已经提交，已有旧列表仍靠 TTL 回收。事务内查询则直接读 MySQL，避免将尚未提交的结果放进共享缓存。[Redis 脚本原子执行](https://redis.io/docs/latest/develop/programmability/eval-intro/)

## D 两种 Redis 用法的故障行为

| 情况 | 公开分类缓存 | JWT 撤销 |
| --- | --- | --- |
| Redis 没有对应键 | 查 MySQL，版本一致时回填 | 存储已就绪时，令牌未被标记为撤销 |
| Redis 连接失败 | 公开查询查 MySQL，本次跳过回填 | 无法确认撤销状态，认证返回 503 |
| Redis 内容不符合预期 | 列表解析失败时回源，并尝试覆盖坏值 | 就绪标记缺失或错误时返回 503 |
| 键到期 | 下一次请求重新加载 | 令牌本身已经到期 |

## E 能省下哪次查询

旧实现每次公开分类请求都查 MySQL。缓存命中时，应用读取一次 Redis，省去一次分类查询。未命中会增加 Redis 读取和回填操作。

对照验证使用相同的列表和 MockMvc 请求。每组先清键后请求，再立刻发一次命中请求。记录分类 Mapper 调用次数与请求耗时。这个本地样本用于验证读取路径和观察延迟。

初版的 12 对请求中，未命中每次查一次分类表，命中未查分类表。未命中的中位耗时是 5.62 ms，命中是 1.63 ms。这组耗时来自加入版本校验之前。

独立 Redis 在线时，验证了三种管理写入、事务回滚和坏值回源。停止该 Redis 后再次请求公开分类接口，MySQL 返回列表，HTTP 状态为 200。
