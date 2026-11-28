---
title: 从一次 LocalHub 查询理解 Redis Cluster
template: doc
lang: zh
---

Redis Cluster 把 Redis 的键分给多个主节点保存。打开 LocalHub 的活动页时，应用照常读取分类缓存。Redis 客户端会根据键名找到负责这份缓存的节点。

## A 从一个 Redis 进程到三个主节点

单实例 Redis 中，分类缓存、令牌撤销记录等键都由同一个 Redis 进程处理。LocalHub 的本地集群脚本启动三个独立的 Redis 进程，端口是 `7001`、`7002`、`7003`。每个主节点负责保存一部分键。把数据和读写工作分给多个节点，叫作分片。[LocalHub 启动脚本](../../../scripts/start-local-redis-cluster.ps1) · [Redis Cluster 官方教程](https://redis.io/docs/latest/operate/oss_and_stack/management/scaling/)

三个端口是应用连接集群时的种子地址。可以把种子地址理解为用来问路的入口。Lettuce 是 LocalHub 使用的 Redis 客户端，它从集群获取一张「哪个槽由哪个节点负责」的表。后续命令按这张表路由。三个地址描述的是节点入口，客户端会按需管理实际连接。[应用 Redis 配置](../../../src/main/resources/application.yml#L26)

## B 键怎样找到负责它的节点

Redis Cluster 把整个键空间分成 `16384` 个槽，编号从 `0` 到 `16383`。槽就是分给节点管理的一组键的编号。可以先把它想成一个目录。键名决定目录编号，集群的槽位表决定这个编号归哪个主节点。

```flow LR
分类列表键 -> 算出槽 15723 -> 查槽位表 -> 向负责该槽的主节点发命令
```

例如 `localhub:cache:categories` 会算到槽 `15723`。只要键名不变，这个槽号就固定。假设以后迁移了这个槽，它的负责节点会变，分类键的槽号仍是 `15723`。客户端拿着旧的槽位表发错节点时，Redis 可以返回 `MOVED`，告诉它把命令发往哪个地址。[槽位与 MOVED 规则](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/)

## C 一次分类查询怎样跑完

```sequence num
访客 -> LocalHub: GET /api/categories
LocalHub -> 槽 15723 的主节点: MGET 分类列表和缓存版本
槽 15723 的主节点 --> LocalHub: 返回列表 JSON 和版本
LocalHub --> 访客: 返回启用分类列表
```

图中是命中缓存的情况。`PublicCategoryCache` 调用 `multiGet()`，Lettuce 将命令发到负责槽 `15723` 的主节点。缓存为空时，应用查 MySQL，然后把结果交给同一个槽上的 Lua 脚本。脚本先比较版本，版本仍相同才回填。管理员提交分类变更后，另一个脚本在这个槽里推进版本并删掉旧列表。[分类缓存源码](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java#L62) · [版本回填脚本](../../../src/main/resources/lua/refill-public-category-cache.lua)

## D 为什么分类和令牌都用了大括号

分类回填脚本需要同时访问列表键和版本键。Redis 要求一段涉及多个键的 Lua 脚本所用的键落在同一个槽。两个键刚好在同一台主节点、却落在不同槽，也会违反这个要求。`{...}` 里的文本叫哈希标签，有标签时 Redis 只用这段文本计算槽号。[哈希标签规则](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/#hash-tags)

| 一起使用的键 | 算槽时使用的文本 | 槽号 |
| --- | --- | --- |
| `localhub:cache:categories` 和 `{localhub:cache:categories}:version` | `localhub:cache:categories`。第一个键用全名，第二个键用标签 | `15723` |
| `localhub:auth:{auth-revocation}:ready` 和 `localhub:auth:{auth-revocation}:revoked:<jti>` | 两者都用 `auth-revocation` | `7184` |

令牌查询把所有撤销键和 `READY_KEY` 放进同一个槽，为的是一次 `MGET` 同时看到存储就绪标记和当前令牌的撤销记录。因此集群能把认证和分类分到不同的槽，但 JWT 撤销查询本身集中在负责槽 `7184` 的主节点。[分类键名](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java#L28) · [JWT 键名](../../../src/main/java/com/localhub/auth/service/impl/TokenRevocationServiceImpl.java#L20)

## E 三个主节点里有一个停了会怎样

分片负责分摊数据，副本负责复制某个主节点的数据。如果集群允许自动故障转移，符合条件的副本就能接替故障主节点，负责同一组槽。LocalHub 本地脚本配置的是三主、零副本。每份数据只在对应主节点上，其他两个主节点负责各自的槽。[本地拓扑脚本](../../../scripts/start-local-redis-cluster.ps1#L35) · [Redis Cluster 副本与配置](https://redis.io/docs/latest/operate/oss_and_stack/management/scaling/#redis-cluster-configuration-parameters)

本地脚本还要求所有槽都可用。一台主节点被集群确认故障后，它的槽没有副本接管，整个集群可能拒绝命令。匿名分类请求遇到 Redis 故障可以查 MySQL。带有效 JWT 的认证请求需要确认令牌是否已撤销，查不了就返回 `503`。[LocalHub 的故障处理约定](../../../README.md#redis-cluster-与-jwt-迁移)
