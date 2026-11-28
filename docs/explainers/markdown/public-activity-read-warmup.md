---
title: 活动详情读侧缓存与预热
template: doc
lang: zh
---

## A 普通活动先接入按需缓存

普通活动的 `GET /api/activities/{id}` 先查 MySQL。一次查询确认活动已发布，并读出展示资料版本和可展示场次。场次时间、容量和余量从本次查询取得。配置中的热点活动先读取短时详情快照。

Redis 保存活动介绍、分类与场馆展示资料。缓存命中时，接口省去完整展示资料查询。它用 MySQL 返回的场次信息组装响应。

```sequence num
访客 -> 详情服务: GET 活动详情
详情服务 -> MySQL: 校验发布状态，读取资料版本和实时场次
MySQL --> 详情服务: 资料版本与场次
详情服务 -> Redis: 按活动 ID 和版本读取展示资料
Redis --> 详情服务: 返回资料，未命中则回源
详情服务 --> 访客: 组装展示资料与实时场次
```

### A 的评论：怎样减少热点详情的 MySQL 查询

现有实现把资料版本、活动可见性和实时场次放在同一条 SQL 查询。把版本移到 Redis 后，如果每次还要查 MySQL 的场次与余量，命中请求仍然执行一次 SQL。[当前详情入口](../../../src/main/java/com/localhub/activity/service/impl/ActivityServiceImpl.java#L139)

| 一次正常读取 | Redis 命中 | Redis 未命中 |
| --- | --- | --- |
| 公开分类列表 | 0 条 SQL | 1 条分类查询 |
| 普通活动详情 | 1 条 SQL，同时读发布状态、版本和场次 | 2 条 SQL，再查完整展示资料 |
| 配置为热点的详情 | 命中短时快照时 0 条 SQL | 回到普通详情路径，展示资料缓存命中则 1 条，否则 2 条 |

这里统计的是详情或分类业务查询。普通详情缓存命中一次，省下的是完整展示资料 SQL。若以一条 SQL 就能查齐整页的方案为基准，当前命中也是一条，冷请求则有两条。实际成本还取决于 SQL 的返回字段、数据量和 Redis 往返，查询次数可以从代码数出，耗时要实测。

分类列表整份放在 Redis。命中时直接返回。未命中时记录 Redis 里的版本，查库后由 Lua 检查版本是否变化。分类更新提交后，Lua 递增版本并删除旧列表，拦住失效成功后才完成的旧回填。[分类读写实现](../../../src/main/java/com/localhub/category/service/impl/PublicCategoryCacheImpl.java)

分类的旧请求和新请求共用一个列表键，必须在同一次脚本里比较 Redis 版本并写列表。活动展示资料把版本写进键名，旧请求最多回填旧键。每次详情从 MySQL 得到当前版本后，只读对应的键。旧键会与新键短暂共存，随后按 TTL 过期。分类依赖提交后通知 Redis 失效，活动展示资料依赖影响版本的字段随业务更新而变化。[分类回填 Lua](../../../src/main/resources/lua/refill-public-category-cache.lua) · [活动资料版本计算](../../../src/main/resources/mapper/ActivityMapper.xml#L209)

MySQL 提交与 Redis 失效之间有时间窗口，失效失败时旧数据可能保留到过期。

配置中的热点活动先读 Redis 快照。命中时直接取得展示资料和场次，在服务端按当前时间过滤已开始或已截止的场次。未命中时，由拿到同槽租约的实例查库并回填。其他实例等待 25 毫秒再读一次，仍未命中时各自查库以返回结果。[快照入口](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailSnapshotImpl.java)

快照最多保留 5 秒，从回源前取得租约时计时。回填只使用租约的剩余 TTL，命中也不会续期。分钟级 Job 继续预热展示资料，短时快照由热点访问按需回填。正式预约仍按 MySQL 实际余量和候补规则执行。

### 租约怎样决定谁能回填快照

租约是应用用 Redis 键表示的一段限时回填资格。以配置为热点的 `1606` 为例，数据存在 `localhub:cache:activity:{1606}:snapshot`，资格存在同槽的 `localhub:cache:activity:{1606}:snapshot:lease`。租约键的值是这一次申请生成的 UUID。Lua 用 `SET ... NX PX 5000` 申请，`NX` 要求租约键尚不存在，`PX` 设置 5000 毫秒有效期。[申请脚本](../../../src/main/resources/lua/claim-public-activity-detail-warmup.lua) · [Redis SET](https://redis.io/docs/latest/commands/set/)

```sequence num
请求 A -> Redis: 快照未命中，申请租约，写入 UUID A
请求 A -> MySQL: 加载活动详情
请求 B -> Redis: 快照未命中，申请租约失败
请求 B -> 请求 B: 等 25 毫秒后再读一次
请求 A -> Redis: 核对 UUID A，发布快照，删除租约
```

如果 B 再读时已经有快照，就用它响应。如果仍然没有，B 可以查库响应，但不会发布快照。因此租约主要约束谁能写 Redis，并给其他请求一次复用结果的机会。A 如果查了 2 秒，脚本用 `PTTL` 读出租约剩余的约 3 秒，并把这个时间用作快照 TTL。[请求回填分支](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailSnapshotImpl.java#L70) · [发布快照脚本](../../../src/main/resources/lua/publish-public-activity-detail-snapshot.lua)

如果 A 超过 5 秒才回来，租约已经过期。就算 B 此时拿到新租约，键里也是 UUID B。发布脚本把核对 UUID、写快照和释放租约放在同一次执行中。旧请求看到令牌不匹配就直接结束。管理操作提交后也可以删掉当前租约，撤销在途请求的发布资格。[提交后的失效脚本](../../../src/main/resources/lua/evict-public-activity-detail-snapshot.lua)

例如 `5371` 的页面快照显示剩余 1 个名额。用户 A 预约后，用户 B 可能在快照到期前仍看到 1。B 提交时，MySQL 看到余量已变为 0，返回名额不足。

活动编辑或取消、公开场次新增、改期或取消，提交后会同时删除快照与回填租约。晚到的旧请求无法通过 Lua 的令牌检查。MySQL 提交与 Redis 删除之间仍有时间窗口，删除失败时由短 TTL 兜底。分类、场馆及预约余量变化随快照到期反映。[失效脚本](../../../src/main/resources/lua/evict-public-activity-detail-snapshot.lua) · [发布脚本](../../../src/main/resources/lua/publish-public-activity-detail-snapshot.lua)

详情命中的查询次数已由集成测试验证。页面滞后时间取决于读写发生顺序和快照剩余有效期。

### Controller 取出活动 ID

```java src=src/main/java/com/localhub/activity/controller/ActivityController.java lines=48-54
```

以 `/api/activities/1606` 为例。`@PathVariable` 把路径中的 `1606` 交给参数 `id`，`@Positive` 要求它大于零。Controller 把 ID 交给 Service，再用 `ApiResponse.success(...)` 包装 Service 返回的详情。脚本后面检查的 `response.data.id` 就来自这份详情。[接口源码](../../../src/main/java/com/localhub/activity/controller/ActivityController.java#L48)

### Service 先查版本和场次，再取展示资料

```java src=src/main/java/com/localhub/activity/service/impl/ActivityServiceImpl.java lines=141-172 hl=143,147,152
```

`selectPublishedLiveById(id, LocalDateTime.now(clock))` 把活动 ID 和本次查询的时间传给 SQL。SQL 只接受 `PUBLISHED` 的活动，并通过 `LEFT JOIN` 连接仍在展示范围内的场次。场次必须是 `SCHEDULED`，开始时间和预约截止时间都要晚于传入的 `now`。[实时查询 SQL](../../../src/main/resources/mapper/ActivityMapper.xml#L226)

```xml src=src/main/resources/mapper/ActivityMapper.xml lines=226-246 hl=228,238,244
```

如果 `live.isEmpty()`，说明这条查询没有找到可公开的活动，Service 抛出 `NOT_FOUND`。如果活动已发布但没有符合条件的场次，左连接仍会留下活动这一行，只是 `sessionId` 为 `null`。因此 `live.getFirst()` 仍能拿到资料版本，后面的 `filter` 会把这个空场次滤掉。[Service 的判断与组装](../../../src/main/java/com/localhub/activity/service/impl/ActivityServiceImpl.java#L147)

`getOrLoad()` 收到三个参数。`id` 定位活动，`live.getFirst().detailVersion()` 选定当前版本，`() -> activityMapper.selectPublishedDetailById(id)` 提供回源方法。这段 Lambda 可以等到需要时再执行。缓存命中时，代码直接拿到资料对象，省去这条完整资料 SQL。[完整资料 SQL](../../../src/main/resources/mapper/ActivityMapper.xml#L248)

完整资料 SQL 从活动、分类和场馆取展示字段，同时再次要求活动处于 `PUBLISHED`。它返回一个 `PublicActivityDetailRow`，包含资料版本，供缓存类核对。场次查询早在第一步完成，所以这条 SQL 只连接展示资料所需的表。[完整资料 SQL](../../../src/main/resources/mapper/ActivityMapper.xml#L248)

`map(this::toPublicSessionResponse)` 把每一条实时场次记录转成接口里的场次对象，`toList()` 收成列表。最后 `toPublicDetailResponse(activity, sessions)` 组装两部分数据。标题和场馆等字段来自 `activity`，场次的 `remainingCapacity` 来自刚查出的 `sessions`。[详情转换方法](../../../src/main/java/com/localhub/activity/service/impl/ActivityServiceImpl.java#L1169) · [场次转换方法](../../../src/main/java/com/localhub/activity/service/impl/ActivityServiceImpl.java#L1200)

## B 资料变更后如何选键

键形如 `localhub:cache:activity:{1606}:detail:<version>`。版本取自活动、分类和场馆的关联 ID 与更新时间。资料变更后，下一次查询选择新键。之前开始的查询只会写入它对应的版本键。

新版在 Redis 未命中时查询完整资料。只有查到的版本与首次读取一致才回填。这个版本规则依赖写入更新数据库的更新时间。普通活动读取和热点快照回源都查询发布状态与场次。

### 三条 SQL 共用同一段版本计算

```xml src=src/main/resources/mapper/ActivityMapper.xml lines=209-211
```

`a`、`c`、`v` 分别代表活动、分类和场馆。`CONCAT_WS('|', ...)` 把两个关联 ID 和三个更新时间拼成一个字符串，`SHA2(..., 256)` 将它变成固定长度的版本值。实时详情、完整资料和预热检查都引用同一段表达式，查出来的版本可以直接比较。改场馆名称时，只要场馆的 `updated_at` 随写入更新，同一个活动下一次查询就会得到新版本。[版本表达式](../../../src/main/resources/mapper/ActivityMapper.xml#L209) · [完整资料 SQL 的版本字段](../../../src/main/resources/mapper/ActivityMapper.xml#L248)

### 缓存类先尝试读取

```java src=src/main/java/com/localhub/activity/service/impl/PublicActivityDetailCacheImpl.java lines=53-82 hl=59,67,72
```

快照服务在需要回源时使用 `TransactionTemplate` 执行只读查询。缓存类开头用两个条件判断当前是否处于读写事务。只有实际事务存在且标记为可写时，才直接 `load.get()`。这个分支避免把事务内刚改、尚未提交的资料放进共享 Redis。普通的只读详情请求继续查缓存。[事务判断](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailCacheImpl.java#L59)

Redis 键包含活动 ID 和版本。比如 `{1606}` 是哈希标签，让 `1606` 的不同版本都落到同一槽。`get(key)` 返回字符串，`jsonMapper.readValue(...)` 把它还原成 `PublicActivityDetailRow`。对象存在且内部版本匹配，才会提前返回。[键名和命中判断](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailCacheImpl.java#L67)

JSON 解析失败时继续回源并尝试修复该键。Redis 读取失败时直接回源，这次会跳过回填。[读取异常分支](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailCacheImpl.java#L76)

### 未命中后，再判断是否值得写入

```java src=src/main/java/com/localhub/activity/service/impl/PublicActivityDetailCacheImpl.java lines=84-93 hl=84,86,88
```

`load.get()` 现在才执行完整资料 SQL。`detail == null` 时，Service 会返回 `404`。查到资料后，如果版本与第一次读取不同，这份资料仍会交给 Service，但本次跳过回填。这样可以避免把新版本资料放进按旧版本命名的键。旧版本键靠各自的 TTL 过期。[回填判断](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailCacheImpl.java#L84)

`nextLong(TTL_JITTER_SECONDS + 1)` 产生 `0` 到 `120` 秒的随机值，加到基础的 10 分钟上。这样即使多个活动相近时间写入，也能把过期时间错开一些。`writeValueAsString(detail)` 把资料转成 JSON，`set(key, json, expiry)` 同时写入值和有效期。写入异常会记录警告，随后仍返回已查到的 `detail`。[TTL 常量](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailCacheImpl.java#L29) · [缓存写入](../../../src/main/java/com/localhub/activity/service/impl/PublicActivityDetailCacheImpl.java#L88)

## C 从普通活动到热点预热

先用一个普通活动验证首次回填和后续命中。再由脚本逐个请求热点详情，沿同一个接口填充缓存。脚本使用活动 ID。场次 5371 属于活动 1606，场次 5375 属于活动 1607。

```powershell
.\scripts\warm-public-activity-details.ps1 -ActivityIds 1606,1607
```

默认请求本地 8080。可传 `-BaseUrl` 和 `-IntervalMs`。脚本报告详情请求是否成功。预热是否写入 Redis，可以核对对应键的 TTL。已有缓存命中时沿用该键的剩余 TTL。

```powershell src=scripts/warm-public-activity-details.ps1 lines=14-35 hl=18,20,21,30
```

`Select-Object -Unique` 去掉重复 ID。循环把每个 ID 拼进 `/api/activities/$id`，由 `Invoke-RestMethod` 发出 GET，并等待接口响应。这就是预热能复用按需回填的地方。若 `1606` 对应的当前版本还没缓存，这次 GET 会触发前面那条完整资料 SQL 和 Redis 写入。[脚本请求循环](../../../scripts/warm-public-activity-details.ps1#L14)

脚本检查业务响应 `code` 是否为 `200`，以及 `data.id` 是否等于请求的 ID。失败时把 ID 收进 `$failures`，再继续请求其他活动。相邻请求之间默认等待 `100ms`。全部请求处理完后，只要 `$failures` 还有内容，就抛出包含失败 ID 的错误。接口走 MySQL 回源时也可能返回 `200`，所以脚本的成功输出表示详情读取成功，缓存写入可以用对应键的 TTL 单独确认。[脚本参数](../../../scripts/warm-public-activity-details.ps1#L1) · [响应检查与失败汇总](../../../scripts/warm-public-activity-details.ps1#L19)

## D Job 自动预热热点

```yaml
localhub:
  activity:
    detail-warmup:
      enabled: true
      activity-ids: [1606, 1607]
      interval-ms: 60000
```

Job 默认关闭，活动名单默认为空。名单也决定哪些活动使用短时快照。启用 Job 后，首次延迟一秒，之后默认在每轮结束一分钟后再检查。Job 对名单内的已发布活动查版本。展示资料缓存缺失或剩余有效期不超过两分钟时，才尝试刷新。[配置](../../../src/main/java/com/localhub/activity/config/PublicActivityDetailWarmupConfiguration.java) · [Job](../../../src/main/java/com/localhub/activity/job/PublicActivityDetailWarmupJob.java)

```sequence num
实例 A -> MySQL: 查活动 1606 的当前资料版本
实例 B -> MySQL: 查同一个版本
实例 A -> Redis: 缓存待刷新，申请 30 秒租约成功
实例 B -> Redis: 同一版本的租约已被持有，跳过
实例 A -> MySQL: 查完整展示资料
实例 A -> Redis: 核对租约令牌并写入缓存，释放租约
```

租约键和详情键共享 `{1606}`，两条 Lua 脚本在同槽执行。Job 查到的资料版本必须与最初查询一致。发布脚本还会再次检查 TTL。访客若已填入有效期充足的缓存，Job 保留访客写入的值。实例超时或退出时，租约自然过期，旧令牌无法发布。[申请租约](../../../src/main/resources/lua/claim-public-activity-detail-warmup.lua) · [发布缓存](../../../src/main/resources/lua/publish-public-activity-detail-warmup.lua)

## E 未命中和过期时的边界

| 场景 | 当前处理 |
| --- | --- |
| 多个活动的键同时过期 | 使用 10–12 分钟随机 TTL，预热逐个请求 |
| 已知热点开抢前为空 | 将活动加入 Job 名单，按版本补齐或提前刷新 |
| 同一热点快照过期后并发读取 | 一个请求拿租约回填。其他请求短等后仍未命中时查库 |
| 随机请求不存在的 ID | 校验正整数，MySQL 探查后返回 404，Redis 不积累空键 |
| Redis 不可用或值坏了 | 从 MySQL 读取资料 |

两个访客即使分别进入服务器 A 和服务器 B，提交预约时也访问同一个 MySQL。场次只剩一个名额时，第一个取得该场次行锁的事务检查资格并扣减，提交后第二个事务看到余量为零。热点详情的页面余量会在快照到期或失效后更新。[预约事务](../../../src/main/java/com/localhub/reservation/service/impl/ReservationServiceImpl.java#L131) · [写侧预占方案](../html/hot-reservation-write-warmup.html)

## F 验证范围

普通活动用真实 MySQL 副本和三主 Redis Cluster 验证。缓存命中跳过完整资料查询。改动名额、活动资料、分类和场馆后，接口仍返回当前值。取消活动后返回 404。

实际 HTTP 验证先预热普通活动 1609，再预热 1606、1607。三个 Redis 键均有有效 TTL。热点预热后 64 个请求均返回 200，完整资料 SQL 增量为 0。场次 5371、5375 的剩余名额分别仍是 100、0。

停止测试集群一个主节点后，匿名详情仍返回 200，完整资料查询增加一次。这次验证覆盖回源行为。它没有测量 Redis 故障时的大流量回源能力。

启用 Job 后，用两个独立应用进程共享三节点 Redis Cluster 和隔离 MySQL。未发送 HTTP 请求时，两个热点缓存已建立，完整资料 SQL 共执行两次。另将隔离库中场次 `5371` 的余量设为 `1`，向两个进程各提交一笔预约。结果为一次 `200`、一次 `409`，确认订单只增加一笔，两台实例的详情均返回余量 `0`。

新增快照的定向验证共通过 113 项测试。隔离 MySQL 与三节点 Redis Cluster 上，热点活动首次请求和随后 20 次命中共执行一次实时场次 SQL。快照过期后重新查库。用两个缓存实例验证了改期提交后旧回填被拒绝、回滚保留快照，以及取消后的可见性。
