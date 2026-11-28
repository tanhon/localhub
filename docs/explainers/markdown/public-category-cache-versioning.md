---
title: PublicCategoryCache 的版本校验与并发回填
template: doc
lang: zh
---

**分类列表与版本键在 Redis Cluster 中同槽。** 分类变更成功推进版本后，之前已读到旧列表的请求无法把旧结果留在缓存里。该请求本身仍可以返回它已经查到的列表。

## A 两个键各保存什么

| Redis 键 | 内容 | 有效期 |
| --- | --- | --- |
| `localhub:cache:categories` | 启用分类列表的 JSON | 每次成功回填起算 10 分钟 |
| `{localhub:cache:categories}:version` | 分类列表的失效次数。键缺失时按 `0` 处理 | 不设 TTL |

版本号属于整份分类列表。每次管理端的分类写事务成功提交，回调都会尝试推进一次版本，即使当时列表键已经过期。只要版本键保留，单独删除或过期列表键也不会让版本回到 `0`。[键与 TTL 定义](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java#L28) · [失效脚本](../../../src/main/resources/lua/evict-public-category-cache.lua)

## B 请求如何带着旧版本回填

普通公开请求先用 `multiGet(CACHE_KEYS)` 一次拿到两个键。`snapshot.getFirst()` 是列表 JSON，`snapshot.get(1)` 是同一次读取拿到的版本。列表有效时直接返回。若列表缺失或无法解析，`Objects.requireNonNullElse(..., "0")` 取出查询前的版本，再由 `loadCategories.get()` 查询 MySQL。[读取与回填代码](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java#L70) · [Spring Data Redis `ValueOperations`](https://docs.spring.io/spring-data/redis/docs/current/api/org/springframework/data/redis/core/ValueOperations.html)

Java 把两个键、查库前的版本、列表 JSON 和 `600000` 毫秒交给 `redis.execute()`。Lua 用 `KEYS[1]` 指列表键，`KEYS[2]` 指版本键。`ARGV[1]` 是旧版本，`ARGV[2]` 是列表 JSON，`ARGV[3]` 是 TTL。脚本重新读取当前版本。版本不同就 `return 0`，相同才用 `SET ... PX` 写入列表并设置过期时间，返回 `1`。[回填脚本](../../../src/main/resources/lua/refill-public-category-cache.lua) · [Spring Data Redis 脚本执行](https://docs.spring.io/spring-data/redis/reference/redis/scripting.html)

Java 无论收到 `0` 还是 `1`，都会把刚从 MySQL 查到的 `categories` 返回给本次请求。脚本返回值表示回填是否成功。已经开启事务的调用依然直接查库，跳过读缓存和回填。[事务内分支](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java#L62) · [返回查询结果](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java#L96)

## C 旧列表为什么留不下来

```sequence num
请求 A -> Redis: 列表未命中，记下版本 7
请求 A -> MySQL: 查到包含「桌游」的列表
管理员 -> MySQL: 停用「桌游」并提交
管理员 -> Redis: 失效脚本将版本推进到 8，并删除列表
请求 A -> Redis: 持版本 7 尝试回填
Redis --> 请求 A: 当前版本为 8，拒绝写入
请求 B -> MySQL: 下次未命中，查到停用后的列表
```

也可能是 A 先执行回填脚本。它看到版本仍为 7，会写入旧列表。稍后失效脚本推进到 8，同时删掉刚写进去的列表。[提交后执行失效](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java#L117)

Redis 保证两个脚本彼此之间不会穿插。回填脚本里的比较和 `SET` 连在一起，失效脚本里的 `INCR` 和 `DEL` 也连在一起。如果把比较和 `SET` 拆成两次 Java 调用，失效仍可能插在两次调用之间。[Redis Lua 的原子执行](https://redis.io/docs/latest/develop/programmability/eval-intro/)

## D 这套方案依赖哪些条件

- **Redis 失效要成功。** MySQL 提交和 Redis 推进版本是两步。两步之间仍可能读到旧缓存。如果 Redis 失效失败，应用只记警告，旧列表可继续存在到 TTL 到期。在途查询也可能继续回填旧列表，从回填时重新计 10 分钟 TTL。[回调异常处理](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java#L121)
- **版本键要持续保留。** 例如某个在途请求记住了 `0`，管理员把版本推进到 `1`，随后版本键被清掉。旧请求回填时又会把缺键当成 `0`，这次就能写入。项目 README 已建议 Redis 开启持久化并使用 `noeviction`。运维清分类缓存时，日常失效应执行同样的推进版本和删列表流程。[项目 Redis 部署说明](../../../README.md) · [Redis 淘汰策略](https://redis.io/docs/latest/develop/reference/eviction/)
- **列表和版本都在槽 `15723`。** 列表键按完整键名计算，版本键按括号里的相同文本计算。读取和两个双键 Lua 脚本可以直接在 Redis Cluster 执行。[Redis Cluster 槽位规则](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/#hash-tags)

命中路径从一次 `GET` 变成一次双键 `MGET`。未命中回填和提交后失效各执行一段短脚本。改动集中在一个类和两个脚本里。对目前允许单次请求偶尔读到旧分类的公开列表，这个成本与目标相符。同时未命中的多个请求仍可能各自查库。

## E 实际验证到哪里

我用隔离的 Redis 8.10.0 运行了仓库中的两段 Lua。先失效时，旧版本返回 `0`，新版本返回 `1`。先回填时，随后失效会删掉列表。也确认了只有列表带 TTL，并复现了版本键丢失后旧版本 `0` 可以重新匹配。

项目已有一条更完整的测试。它在请求 A 读完旧数据库记录后暂停，等管理员完成停用，再放行 A。测试检查 A 可以返回旧数据、Redis 中没有被 A 回填的旧列表，并检查下一次请求拿到新列表。这次验证运行的是 Lua 脚本，应用级的 MySQL、Spring 和 Redis 联调测试本轮未执行。[并发集成测试](../../../src/test/java/com/localhub/category/service/impl/ActivityCategoryCacheIT.java#L167)
