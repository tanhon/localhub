# LocalHub 城市活动预约平台

一个用于学习 Spring Boot 的免费城市活动预约项目。MySQL 保存业务状态，Redis 用于 JWT 撤销、公开读缓存和热点预约预占。RabbitMQ 投递普通场次的候补事件，RabbitMQ Stream 持久受理热点场次命令。

> 进度更新：2026-11-15。已完成 Redis 接入及热点预约的本地压测和功能回归。项目当前用于本地学习。

## 1. 当前可以做什么

- 管理分类、场馆、活动和场次，发布草稿活动
- 查询公开活动，创建、取消和查询本人的预约
- 名额不足时申请候补，取消预约后由后台任务按顺序转正
- 生成候补成功通知，查询未读数、标记已读，并通过关联订单ID查看预约详情
- 注册、登录、查看当前用户和登出；个人接口从 `Authorization: Bearer <JWT>` 取得身份，`/api/admin/**` 需要 `ADMIN`，不再接受 `X-User-Id` 作为身份凭据
- 用 MySQL Outbox 生成候补成功和活动重要变更通知；可选启用 RabbitMQ 名额释放链路，支持重试、死信归档和管理员查询
- 为选定的热点场次预热并接收预约、取消和候补命令，按场次有序处理，用户可查询申请结果。管理员可在线调整读侧和写侧热点名单

当前没有前端页面，直接访问 `/` 不会出现首页；先使用 Apifox 调用接口

支付、主办方审核和下单快照仍在 [backlog](docs/backlog.md)。公开分类列表使用 Redis 缓存。分类变更提交后推进版本并删键，版本变化时跳过旧结果回填。Redis 不可用时回源 MySQL。 [公开分类缓存讲解](docs/explainers/markdown/public-category-redis-cache.md)

公开活动详情按版本缓存展示资料。热点活动另用最长 5 秒的完整详情快照，命中时从 Redis 返回。`localhub.activity.detail-warmup.activity-ids` 提供初始名单，管理员可在运行时覆盖。`enabled: true` 启用展示资料定时预热。普通活动的场次和余量每次查询 MySQL。也可以用 `scripts/warm-public-activity-details.ps1` 手动请求详情。[活动详情缓存与预热](docs/explainers/markdown/public-activity-read-warmup.md)

## 2. 启动前准备

| 项目 | 当前要求 |
| --- | --- |
| Java | JDK 21，IDEA项目SDK、Maven运行JDK和终端JDK应保持一致 |
| Maven | 本机已安装并能运行 `mvn -version`，本项目验证使用3.9.14 |
| MySQL | 支持并执行当前schema中的生成列、唯一索引和CHECK约束 |
| Redis | Redis Cluster，负责 JWT 撤销、分类和活动详情缓存、热点预约临时预占。默认种子端口为 `7001–7003` |
| 当前依赖 | Spring Boot 4.1.1、MyBatis-Plus 3.5.17，以pom.xml为准 |
| 工作目录 | 项目根目录，本机为 `D:\Springboot\localhub` |

在项目根目录检查环境：

```powershell
Set-Location 'D:\Springboot\localhub'
java -version
mvn -version
```

如果找不到`mvn`，配置Maven的PATH或使用本机实际的`mvn.cmd`路径；本机路径为`D:\Maven\apache-maven-3.9.14\bin\mvn.cmd`，其他电脑不要直接照搬

### 数据库

1. 在MySQL中准备名为`localhub`的本地学习数据库
2. 首次建库时，选中该数据库后执行 [schema.sql](src/main/resources/db/mysql/schema.sql)

已有数据库和数据时不要删除重建；`CREATE TABLE IF NOT EXISTS`不会自动迁移旧表，表结构调整仍需按对应开发记录处理。本地通知 Outbox 的领取字段升级见[已有库升级](docs/10-outbox-and-scheduling-review.md#已有库升级)。

### 已有数据库升级账号令牌版本

首次建库执行完整的 schema.sql。升级已有库时，先停止旧应用实例，对缺少该列的 app_user 表执行下面的 SQL，然后执行 [schema.sql](src/main/resources/db/mysql/schema.sql) 中的 CREATE TRIGGER 语句。确认触发器 app_user_auth_version_update 已建立，再启动新版应用。升级前签发的令牌缺少版本字段，用户需要重新登录。

```sql
ALTER TABLE app_user ADD COLUMN auth_version BIGINT NOT NULL DEFAULT 0 COMMENT '账号令牌版本';
```

账号改密、禁用或角色变化后，变更前的令牌失效。查询、管理和热点受理入口在认证时核对版本。普通预约与候补的创建和取消在业务事务中复核并锁住账号，变更提交后旧请求无法提交业务修改。热点用户命令在受理和消费时各核对一次。只修改昵称或头像可以继续使用原令牌。主动登出按单枚令牌撤销。[账号版本与认证流程](docs/09-auth-registration-logout-design.md#账号变化后的令牌失效)

### Redis Cluster 与 JWT 迁移

Windows 本地将 Redis 8 的 `redis-server.exe` 和 `redis-cli.exe` 加入 PATH，在项目根目录运行脚本。默认创建三主节点集群，客户端端口为 7001–7003，集群总线端口为 17001–17003。每个节点使用独立目录，数据默认保存在 `%LOCALAPPDATA%/LocalHub/redis-cluster`。关闭节点后用同一命令重启，会读取已有的节点配置和 AOF。

```powershell
.\scripts\start-local-redis-cluster.ps1
redis-cli -p 7001 CLUSTER INFO
```

端口冲突时可给脚本传 `-FirstPort`，并把它打印的三个地址填入环境变量 `LOCALHUB_REDIS_CLUSTER_NODES`。连接已有集群时同样配置该变量，使用逗号分隔的 `host:port`。应用必须能访问集群通告的节点地址。

从旧版切换时，先停止所有旧应用实例，在所有新版实例配置同一份新 JWT 签名密钥。确认集群就绪后初始化新标记，再启动新版并重新登录。旧令牌在验签时失效，旧撤销键无需迁移。分类列表可以由 MySQL 重建。

```powershell
'SET localhub:auth:{auth-revocation}:ready 1 NX' | redis-cli -c -p 7001
'GET localhub:auth:{auth-revocation}:ready' | redis-cli -c -p 7001
```

在 PowerShell 中用上面的管道传入命令，保留本机 Redis CLI 可能从命令行参数中去掉的大括号。

这套拓扑采用主节点读写、AOF 同步落盘、`noeviction` 和完整槽覆盖。JWT 撤销依赖这些记录。Redis 异步复制下，自动提升落后的副本可能丢失已确认的撤销记录，因此本方案禁用副本自动提升。集群不可用或就绪标记缺失时，带有效 JWT 的认证请求返回 `503`。不带 Bearer 令牌的分类请求可以回 MySQL。

用完整节点目录重启时，沿用原标记和撤销记录。如果撤销数据丢失、恢复了旧快照，或回退到旧版撤销实现，先轮换签名密钥，再初始化撤销存储并恢复认证流量。[JWT 撤销讲解](docs/explainers/markdown/jwt-revocation-redis.md) · [Redis Cluster 写安全](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/#write-safety)

### 私有连接配置

首次使用时，将项目根目录的`application-secret.example.yml`复制为`application-secret.yml`，只在私有文件里填写本机用户名和密码；已有私有文件不要覆盖

- `application-local.yml` 会导入工作目录下的私有文件。除数据库凭据外，填入示例中的 `localhub.jwt.secret-base64`；启用或测试 RabbitMQ 时提供 `LOCALHUB_RABBITMQ_PASSWORD`，不把实际值写入公开配置
- 私有文件被Git忽略，不放到`src/main/resources`，不提交或随JAR分发
- IDEA与终端均以项目根目录为工作目录，否则相对导入可能找不到文件
- 同名环境变量会覆盖文件中的属性，IDEA运行配置中的旧值需要自行移除或更新
- 当前数据库地址是`jdbc:mysql://localhost:3306/localhub`，更换数据库地址时同时调整本机配置

`optional:`只表示私有文件不存在时允许继续读取其他配置，不表示数据库可以不需要有效凭据

## 3. 启动项目

### IDEA

运行`com.localhub.LocalHubApplication`，使用JDK21、项目根目录作为工作目录

本地启动建议在Program arguments中填写：

```text
--spring.profiles.active=local --server.address=127.0.0.1
```

### Maven

```powershell
mvn spring-boot:run "-Dspring-boot.run.arguments=--spring.profiles.active=local --server.address=127.0.0.1"
```

默认端口为8080，若已被占用，可以追加`--server.port=8081`，并将Apifox的基础地址同步改为对应端口，不要启动后仍请求旧端口

### 可执行JAR

```powershell
mvn -DskipTests package
java -jar target/core-service-0.0.1-SNAPSHOT.jar --spring.profiles.active=local --server.address=127.0.0.1
```

在项目根目录启动JAR，保证它仍能读到外部私有配置；修改代码后需要重新打包，旧JAR不会自动更新

停止自己启动的前台应用时使用`Ctrl+C`；如果IDEA中已经运行同一端口的实例，先停止它或换端口

## 4. 确认服务可访问

```http
GET http://127.0.0.1:8080/actuator/health
GET http://127.0.0.1:8080/api/categories
GET http://127.0.0.1:8080/api/venues
GET http://127.0.0.1:8080/api/activities?pageNum=1&pageSize=12
```

健康状态应为`UP`，没有业务数据时列表可以为空；接口返回JSON是正常现象，不是前端页面

完整的手工主流程见 [Apifox 最小演示](docs/07-mvp-demo.md)，从注册和登录到候补成功后查看订单。

## 5. 后台任务与测试

| 任务 | 开关 | 当前学习默认值 |
| --- | --- | --- |
| 候补自动转正 | `localhub.waitlist.allocation.enabled` | 默认开启，每轮结束后等待5000ms，每轮最多20个场次、每场次最多5次尝试 |
| 候补失败或失效清理 | `localhub.waitlist.maintenance.enabled` | 默认开启，每轮结束后等待30000ms，每轮最多100个场次 |
| 站内通知 Outbox | `localhub.outbox.processing.enabled` | 默认开启，间隔 5000ms，处理候补成功和活动变更事件 |

这些是处理数量和调度间隔，不是完成时限或性能承诺；实际耗时受查询、锁等待和数据量影响

手工演示自动转正和通知时保持相应任务开启；只想检查启动且不处理已有后台工作时，可追加以下参数：

```text
--localhub.waitlist.allocation.enabled=false --localhub.waitlist.maintenance.enabled=false --localhub.outbox.processing.enabled=false
```

RabbitMQ 演示单独启用：`local` 已声明拓扑，但仓库默认不登记名额释放事件、不启动发布 Job 和消费监听器。三个开关、数据库前置条件和验证范围见[第二版路线的 RabbitMQ 小节](docs/08-v2-roadmap.md#v2-c用rabbitmq承载投递)。

Outbox 每 30 秒记录通知与发布任务的最老待处理事件、重试和失败，并单独记录 RabbitMQ 已确认但仍待业务处理的候补事件。管理员可将日志中的事件 ID 填入 `GET /api/admin/outbox-events/{eventId}`，查询当前处理状态、发布状态、重试次数和最近错误。

自动化测试按所测功能隔离数据、队列和任务开关：

```powershell
# 单元与配置测试，默认不选择名称以IT结尾的测试
mvn test

# 退出登录集成测试，需要 MySQL 和已初始化的测试 Redis Cluster
mvn '-Dtest=LogoutIT' test

# 仅在专用测试 Redis Cluster 上运行缺少就绪标记的用例
mvn '-Dtest=LogoutIT' '-Dlocalhub.test.redis.isolated=true' test

# 分类缓存验证，需要 MySQL 和已初始化的专用测试 Redis Cluster
mvn '-Dtest=ActivityCategoryCacheIT' '-Dlocalhub.test.redis.isolated=true' test

# 仅在专用测试集群停掉一个主节点且 cluster_state:fail 后执行
mvn '-Dtest=LogoutIT#unavailableCluster_shouldReturn503ForAuthenticationAndLogout,ActivityCategoryCacheIT#unavailableCluster_shouldStillServePublicCategoriesFromMySql' '-Dlocalhub.test.redis.isolated=true' '-Dlocalhub.test.redis.unavailable=true' test

# 取消预约、候补转正和通知回归，需要真实 MySQL 和 RabbitMQ
mvn '-Dtest=ReservationCapacityEventIT' test

# 死信归档定向回归，需要真实 MySQL 和 RabbitMQ
mvn '-Dtest=WaitlistAllocationListenerIT,WaitlistAllocationDeadLetterListenerTest,AdminWaitlistFailureControllerTest' test
```

热点预约的初始 HTTP 基线记录了集中竞争下的行锁等待。热点写侧实现后的调参实验使用独立数据库，对比同一 Service 层并发负载。[初始基线](docs/explainers/markdown/hot-reservation-baseline.md) · [调参对照](docs/explainers/markdown/hot-reservation-load-tuning.md)

### 热点预约写侧

管理员可携带 ADMIN JWT 在运行时调整两份名单。已经运行的实例直接读取共享名单，无需逐台重启。

| 操作 | 接口 | 生效方式 |
| --- | --- | --- |
| 查看活动详情热点名单 | `GET /api/admin/activity-detail-hotspots` | Redis 中的名单优先，首次使用配置初始值 |
| 替换活动详情热点名单 | `PUT /api/admin/activity-detail-hotspots` | 请求体 `{"activityIds":[1606,1607]}`，传空数组清空；下次详情请求读取新名单 |
| 查看预约热点名单 | `GET /api/admin/hot-sessions` | 查询待预热和已登记场次，包含配置中尚未登记的初始值 |
| 加入预约热点名单 | `PUT /api/admin/hot-sessions/{sessionId}` | 先登记 `PENDING`，预热任务切到 `READY` 后开始受理热点申请 |
| 移除预约热点名单 | `DELETE /api/admin/hot-sessions/{sessionId}` | 已运行场次先排空，状态变为 `DISABLED` 后恢复普通预约入口 |

读侧预热开关仅控制定时预热，在线名单也用于请求时的快照选择。写侧开关关闭时仍可维护名单，新增场次等待预热。已经运行的场次移除后，需要写侧维护任务运行才能排空。可通过 `GET /api/admin/hot-sessions/{sessionId}` 查看进度。`DISABLED` 会覆盖启动配置里的同一个 ID，主动重新加入时会按当前余量建立新代次。读侧覆盖名单保存在 Redis 的 `localhub:hotspots:activity-details` 键，若该键丢失则回到初始配置。写侧名单状态保存在 MySQL 的热点控制表。

场次控制表和申请结果表统一由 [schema.sql](src/main/resources/db/mysql/schema.sql) 创建。新建库和缺少热点表的已有库都可在目标库执行该文件。已有表及数据会保留，已有表的列定义需另行迁移。普通预约入口也会查询控制表，以识别已切换为热点的场次。

热点功能默认关闭。启用前准备 Redis Cluster 与启用了 `rabbitmq_stream` 插件的 RabbitMQ 集群，并保证应用可访问 Stream 对外公布的地址。使用三副本时，部署时核对每条热点日志的副本数。应用复用 `spring.rabbitmq` 的账号和虚拟主机，Stream 引导节点单独配置。所有应用实例使用相同的场次名单、日志前缀及发送时限，Redis、应用与 RabbitMQ 使用同步时钟。

```yaml
localhub:
  hot-reservation:
    enabled: true
    session-ids: [5371, 5375]
    stream-nodes: [mq1:5552, mq2:5552, mq3:5552]
    replicas: 3
```

预热后的场次通过 `POST /api/hot-sessions/{sessionId}/commands` 提交命令，通过 `GET /api/hot-sessions/{sessionId}/commands/{requestId}` 查本人结果。HTTP 202 表示申请已持久受理。返回 503 且状态为 `UNKNOWN` 时，保留同一申请号查询或重试。管理员通过 `POST /api/admin/hot-sessions/{sessionId}/pause` 启动排空，查询 `GET /api/admin/hot-sessions/{sessionId}` 等待 `PAUSED`，修改后调用 `POST /api/admin/hot-sessions/{sessionId}/resume`。已经切换的场次由数据库控制表隔离，关闭应用开关会暂停运行，保留该隔离状态。

管理员调用 `GET /api/admin/hot-sessions/{sessionId}/publish-backlog`，可查 Redis 待发、Stream 消费和 MySQL 待同步 Redis 的积压。传 `?requestId=<原申请号>` 可查看该笔申请的当前阶段和已有结果。Stream 的 `offsetLag` 是日志末条确认位置与 MySQL 消费位置之差，单位为偏移量。RabbitMQ 4.3 以下若缺末条位置，偏移差为空。队首申请及重试详情来自当前活跃消费者所在实例，其他实例可能查不到。Redis 队列不可读或有界查询没有找到最老申请时，对应字段为空。

RabbitMQ 发布持续异常时，场次可停留在排空阶段。待发集合清空后，消费者处理到屏障才完成正常暂停或停用。[补发退避与暂停屏障](docs/explainers/markdown/hot-reservation-publish-retry.md)

在 Windows 学习环境中执行 `python scripts/run-hot-reservation-tests.py` 可创建独立种子副本、三节点 Redis 和三节点 RabbitMQ，完成两应用实例验证后清理运行资源。需要 Python/PyYAML、Java 21、Maven、PowerShell 7、MySQL 和 Redis 命令行及 Docker。可用 `--benchmark after` 测量当前默认配置，测试报告和测量结果保存在 `target/`。启用热点写侧后，可用管理接口检查消费位置，在 RabbitMQ 管理页面查看日志尾部、磁盘剩余空间和节点告警。[热点预约流程与接口](docs/explainers/markdown/hot-reservation-write-warmup.md)

集成测试使用已配置的本地学习库。`ReservationCapacityEventIT` 使用 `local`，在测试中开启名额事件、发布和消费，并隔离 Redis 撤销查询。

## 6. 常见现象

| 现象 | 先检查什么 |
| --- | --- |
| 访问8080拒绝连接 | 启动日志是否完成、实际端口、应用是否已退出 |
| 根路径返回404或没有页面 | 当前没有前端，缺失资源已统一返回404，改用上面的API和健康检查地址 |
| 数据库提示using password: NO | 工作目录、local配置、私有文件和同名环境变量覆盖 |
| 返回400 | ID是否为正数、JSON格式、必填时间和时间先后顺序 |
| 返回401 | `Authorization: Bearer <JWT>` 是否缺失、过期、无效或已撤销 |
| 返回403 | 当前 JWT 是否具有该接口所需的角色，例如管理接口需要 `ADMIN` |
| 返回404 | 请求路径或资源是否存在、使用了通知 ID 还是订单 ID、订单是否属于当前令牌用户 |
| 返回409 | 重复预约、名额不足、候补队列存在或当前状态不允许操作 |
| 候补暂未转正 | 任务开关、预约时间、活动和场次状态、剩余名额、队列顺序以及异常日志 |

### 本次Windows运行环境的启动注意项

2026-10-25在本次执行环境的JBR21.0.8下，不加额外参数启动时，Tomcat内部的Java NIO回环连接报`Unable to establish loopback connection`，异常链包含`UnixDomainSockets`和`Invalid argument: connect`

本次检查在**单个Java进程**上指定较短且可写的Unix域套接字临时目录后启动成功，未修改全局配置：

```powershell
java "-Djdk.net.unixdomain.tmpdir=D:/Springboot/localhub/target" -jar target/core-service-0.0.1-SNAPSHOT.jar --spring.profiles.active=local --server.address=127.0.0.1
```

只在遇到相同异常时考虑这个本机排查方式，其他电脑应换成实际存在、较短且可写的目录；该参数放在`-jar`之前，不是Spring应用参数，也不是数据库或业务代码修复，不保证能解决其他原因导致的启动失败

IDEA中对应填入VM options，正常启动的配置无需改动；参数依据见 [OpenJDK网络属性说明](https://github.com/openjdk/jdk/blob/master/src/java.base/share/classes/java/net/doc-files/net-properties.html)

历史验证（2026-10-25）：当时 587 项测试及打包通过；真实 HTTP 核对了健康检查、公开列表、缺少身份时的 401 和根路径的 404。这是第一版基线，不是当前代码的全量回归结果。

## 7. 阅读路线

- [项目简介](docs/01-project-brief.md)
- [第一版范围](docs/02-mvp-scope.md)
- [业务流程](docs/03-business-flow.md)
- [预约开发记录](docs/04-reservation-development.md)
- [候补开发记录](docs/05-waitlist-development.md)
- [第一版收尾与验证记录](docs/06-mvp-completion.md)
- [Apifox最小演示](docs/07-mvp-demo.md)
- [第二版实施路线与验证记录](docs/08-v2-roadmap.md)
- [注册与登出](docs/09-auth-registration-logout-design.md) · [本地通知 Outbox](docs/10-outbox-and-scheduling-review.md)
- [Outbox 人工重试接口与保留策略](docs/10-outbox-and-scheduling-review.md#15-outbox-人工重试接口与保留策略)
- [活动重要变更与通知](docs/11-activity-changes-and-notifications.md) · [锁与事务治理](docs/12-locking-and-transactions.md)
- [RabbitMQ 死信与归档](docs/explainers/html/waitlist-consumer-dead-letter.html) · [死信归档并发实测](docs/explainers/html/waitlist-dlq-throughput.html)
- [后续候选需求](docs/backlog.md)

启动参数和外部配置加载方式参考 [Spring Boot官方文档](https://docs.spring.io/spring-boot/reference/features/external-config.html)
