---
title: 分类缓存的 Redis 哈希标签和单键方案
template: doc
lang: zh
---

## A Redis Cluster 怎样分配键

Redis Cluster 将键空间分成 16384 个哈希槽，由多台主节点分担。写入一个键时，先根据键名算槽，再找到负责该槽的主节点。带有效 `{...}` 标签的键只用括号里的内容算槽。[Redis Cluster 规范](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/)

| 键名 | 算槽使用的文本 | 槽号 |
| --- | --- | --- |
| `localhub:cache:{categories}:data` | `categories` | 10162 |
| `localhub:cache:{categories}:version` | `categories` | 10162 |

这两个键放在同一个槽，由同一主节点处理。它们可以一起参与一次 `MGET` 或同一段 Lua。两份数据各有自己的键名，删除和过期也分别处理。分类回填的原子性来自 Lua。

## B LocalHub 怎样保留现有列表键

列表键保留原名。版本键加上等于列表键全名的哈希标签，让两键同槽。

| 用途 | 当前键名 | 槽号 |
| --- | --- | --- |
| 列表 | `localhub:cache:categories` | 15723 |
| 版本 | `{localhub:cache:categories}:version` | 15723 |

列表键用整个键名算槽。新版本键用括号中的同一段文本算槽，因此可以保留列表键原名。

## C 把版本和列表放进一个 JSON

可以把两项存进一个 Redis 字符串。关键是列表失效后仍能识别旧请求带来的版本。用当前的递增版本方案时，管理员改动分类后可以保留版本并把列表清空。

```json
{"version":8,"data":null}
```

请求 A 查库前记住版本 7。管理员写入上面的状态后，A 的 Lua 脚本读取当前版本 8，因此拒绝回填。版本比较和写入仍在同一段 Lua 内完成。

## D JSON 里的两个属性如何过期

普通 Redis 字符串的 TTL 作用于整个键。给这个 JSON 设置 10 分钟 TTL，会让列表和版本一起消失。如果缺键仍被解释为初始版本 0，早先记住版本 0 的请求就可能误以为版本没变。

一种做法是让 JSON 键常驻。列表携带 `expiresAt`，读取时用它判断列表是否过期。失效时清空列表但保留推进后的版本。

另一种做法是用一个 Redis Hash。把 `version` 和 `data` 存为两个字段。Redis 7.4 起，`HEXPIRE` 可以只给 `data` 设置 10 分钟 TTL。失效脚本推进 `version` 并删除 `data`。[Redis HEXPIRE](https://redis.io/docs/latest/commands/hexpire/)

## E 放回当前项目看

LocalHub 默认连接 Redis Cluster。列表键用原生 TTL，版本键持续保存。两个 Lua 脚本在槽 15723 内处理失效和回填。

JWT 的就绪标记和撤销键共用 `{auth-revocation}`，落到槽 7184。认证可以在一次 `MGET` 内读两者。按本地三主节点的槽分配，认证和分类由不同主节点处理。

## F 一个主节点不可用时

撤销记录用于认证。异步副本可能缺少刚确认的撤销写入。本地集群禁用自动提升，主节点故障时等待原数据恢复。带有效 JWT 的认证请求返回 `503`。匿名分类查询可以回 MySQL。[Redis Cluster 写安全](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/#write-safety)

切换前按 README 轮换签名密钥，再初始化新就绪标记。已有集群用原节点目录正常重启时，保留原标记和撤销键。[启动与切换步骤](../../../README.md#redis-cluster-与-jwt-迁移)
