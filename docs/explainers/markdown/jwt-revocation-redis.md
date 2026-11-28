---
title: LocalHub 的 JWT 撤销迁移到 Redis
template: doc
lang: zh
---

## A 迁移的是撤销记录

LocalHub 用 `jti` 标识单枚 JWT。同一账号登录两次会拿到不同的 `jti`。退出时登记当前令牌的 `jti`，之后认证查到这条记录就拒绝该令牌。

```callout info 当前工作区
当前实现由 `TokenRevocationServiceImpl` 读写 Redis Cluster。MySQL 撤销清理任务已移除，旧表的建表语句保留。切换现有实例前需要轮换 JWT 签名密钥。
```

## B 从退出登录到下一次请求

假设用户 12:00 登录，令牌 A 在 12:15 到期。他又登录了一次，拿到令牌 B。12:05，他用令牌 A 调用 `POST /api/auth/logout`。

```sequence num
用户 -> JWT 认证: 带令牌 A 请求退出登录
JWT 认证 -> 撤销服务: 验签通过后查 A 的 jti
撤销服务 --> JWT 认证: 尚未撤销
JWT 认证 -> 退出接口: 交付已验证的 JWT
退出接口 -> 撤销服务: 登记 A 的 jti
撤销服务 --> 退出接口: 写入成功
退出接口 --> 用户: 200
用户 -> JWT 认证: 再带 A 请求个人接口
JWT 认证 -> 撤销服务: 查询 A 的 jti
撤销服务 --> JWT 认证: 已撤销
JWT 认证 --> 用户: 401
```

这时 A 的签名仍可能通过校验。撤销检查拦住了 A。B 有自己的 `jti`，仍按原规则认证。已经通过认证的在途请求可以继续执行。

`AuthController.logout()` 从验证过的 JWT 取出编号、用户 ID 和到期时间。`JwtConfiguration.jwtDecoder()` 先验签和校验声明，再查撤销，最后复查有效期。

服务的 `revoke()` 校验编号和参数，确认就绪标记存在，再计算剩余 TTL。它用 `setIfAbsent()` 一次写入撤销键和过期时间。

服务的 `isRevoked()` 用 `multiGet()` 同时读取就绪标记和撤销键。两者共用 `{auth-revocation}` 标签，在同一槽内读取。`tokenKey()` 校验小写 UUID 并生成键名。`requireReady()` 将无效就绪标记作为存储故障抛出。

## C MySQL 和 Redis 分别做什么

| 环节 | 旧 MySQL 实现 | 当前 Redis 实现 |
| --- | --- | --- |
| 退出时写入 | 在 `auth_revoked_token` 插入一行，保存编号、用户 ID 和时间 | 写入 `localhub:auth:{auth-revocation}:revoked:<jti>`，值为 `1`，同时设置 TTL |
| 每次有效 JWT 的撤销查询 | 按 `jti` 查一次 MySQL 主键 | 用一次 `MGET` 读就绪标记和撤销键 |
| 同一令牌并发退出 | 由主键和幂等插入保留一行 | 用 `SET NX`，已有键保留首次设定的到期时间 |
| 到期回收 | 定时任务按索引分批删除旧记录 | Redis 按各键 TTL 管理过期，已移除应用清理任务 |

TTL 是键剩余的存活时间。撤销键保留到 JWT 的 `exp` 再加 60 秒。示例中的 A 在 12:05 退出登录，TTL 约 11 分钟。12:15 到期后 JWT 本身会被拒绝。到约 12:16，Redis 键可以过期。

Redis 能用一次 `SET` 同时写值和设置 TTL。把两者拆开，会留下写入成功但未设置过期的窗口。[Redis SET](https://redis.io/docs/latest/commands/set/) · [Redis MGET](https://redis.io/docs/latest/commands/mget/)

## D 哪些接口受影响

退出登录和进入 JWT 认证的请求会查 Redis。个人接口包括当前用户、预约、候补和通知。管理接口同样先做 JWT 认证，再判断管理员角色。

不带 Bearer 令牌的登录、注册和公开查询，无需查询撤销存储。预约名额、候补顺序和通知记录仍按各自的 MySQL 规则处理。分类缓存是后续独立改动。

| 认证时读到的状态 | 请求结果 |
| --- | --- |
| 存储已就绪，当前 `jti` 没有撤销键 | 继续检查有效期与接口权限 |
| 存储已就绪，当前 `jti` 有撤销键 | 返回 `401` |
| Redis 查询失败，或就绪标记缺失 | 返回 `503` |

## E 收益和运行代价

每次通过签名与声明校验并进入撤销检查的请求，少一次 MySQL 主键查询，多一次 Redis 查询。业务查询仍按原流程执行。Redis 在内存中按键读取，认证路径有降低延迟的可能。实际差值要用相同请求量测量。

每个撤销键各自到期，应用省去周期清理 SQL、批次控制和清理调度。撤销值只需一个标记。需要审计退出操作时，应另存审计记录。

Redis 成为认证依赖。方案使用独立数据目录、AOF 同步落盘和 `noeviction`。撤销操作读写主节点。集群禁用副本自动提升，避免读到缺少近期撤销记录的副本。就绪标记可识别未初始化的存储，无法证明所有撤销键完整。[Redis 持久化](https://redis.io/docs/latest/operate/oss_and_stack/management/persistence/) · [Redis Cluster 写安全](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/#write-safety)

## F 如何切换和验证

切换时按已选方案轮换 JWT 签名密钥。先停旧实例接收请求，再让所有新版实例使用同一份新密钥。旧令牌会在验签时失效，用户需要重新登录。因而可以从空的撤销集合开始，无需回填旧表。

如果撤销数据丢失、恢复了旧快照，或回退到 MySQL，先再次轮换签名密钥，再恢复认证流量。这样旧令牌即使缺少对应记录，也过不了验签。

切换后验证旧密钥签发的令牌失效。新令牌 A 退出后返回 `401`，同账号的令牌 B 仍可用。检查 TTL 覆盖 JWT 有效期。Redis 带持久卷重启后，A 仍被拒绝。断连或缺少就绪标记时，认证返回 `503`。
