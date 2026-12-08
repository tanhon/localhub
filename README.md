# LocalHub 城市活动预约系统

基于 Spring Boot 4 与 Java 21 的城市活动预约后端服务。系统以 MySQL 作为业务数据的权威来源，使用 Redis Cluster 承载 JWT 撤销、公开读缓存和热点预约预占，使用 RabbitMQ 投递普通候补分配信号，使用 RabbitMQ Stream 顺序受理热点场次命令。

## 技术栈

| 分类 | 技术选型 |
| --- | --- |
| 核心框架 | Java 21、Spring Boot 4.1.1（Web MVC、Validation、Actuator） |
| 认证与安全 | Spring Security、OAuth2 Resource Server、HS256 JWT、BCrypt |
| 数据持久层 | MySQL、MyBatis-Plus 3.5.17 |
| 缓存与原子控制 | Redis 8 Cluster、Spring Data Redis（Lettuce）、Lua 脚本 |
| 异步消息与流 | RabbitMQ 4.x（Spring AMQP）、RabbitMQ Stream（`stream-client` 1.13.1） |
| 测试与构建 | Maven、JUnit 5、Mockito、MockMvc |
| Agent 扩展服务 | Python 3.12+、FastAPI、LangGraph、Qdrant（`agent-service/`） |

## 核心功能

- **活动与场次管理**：支持分类、场馆、活动和场次的全生命周期管理；已发布活动发生名称、场馆、时间或地点变更时，记录不可变变更快照并异步通知参与用户。
- **预约与候补**：支持预约、取消、满额候补、取消候补及超时/取消自动结算；取消预约释放名额后，优先按排队顺序为候补用户转正并发送站内通知。
- **高并发热点预约**：支持运行时动态切换读侧和写侧热点名单。热点场次通过 Redis Lua 原子预占、RabbitMQ Stream 持久受理与 MySQL 顺序落库分流峰值，支持在线暂停排空、恢复切代与全链路积压诊断。
- **可靠异步与死信恢复**：基于 MySQL Outbox 实现站内通知投递与候补名额信号发布，提供人工重试、消费死信归档与单事务人工复核恢复。
- **身份认证与权限控制**：基于 Spring Security + HS256 JWT，支持 15 分钟短效 Access Token + 14 天 `HttpOnly` Cookie Refresh Token（严格单次轮换与历史令牌复用整链撤销）、账号改密/禁用/角色变更即时失效（`auth_version`）与单枚令牌登出撤销；用户接口按 JWT 身份隔离资源归属，`/api/admin/**` 统一要求 `ADMIN` 角色。

## 架构与关键设计

```text
HTTP 请求 ──► Spring Security (HS256 JWT + auth_version + Redis 撤销校验)
                 │
                 ├── 公开读接口 ──► Redis Cluster (分类版本缓存 / 活动详情与热点快照) ──► MySQL
                 ├── 普通预约/候补 ──► MySQL 事务 (统一锁顺序) ──► Outbox ──► RabbitMQ ──► 候补转正 / 死信归档
                 └── 热点预约写侧 ──► Redis Lua (5 键同槽预占) ──► RabbitMQ Stream ──► 单活跃消费者 ──► MySQL
                                                                                         └── 周期维护：结果结算 / 补发 / 屏障排空
```

### 1. 热点预约三段式写侧
- **同槽原子准入**：每个热点场次在 Redis Cluster 中维护 5 个同槽键，通过 `src/main/resources/lua/` 下 9 个 Lua 脚本完成初始化、准入预占、发布确认、补发租约与结果结算。
- **确定性受理语义**：仅当 RabbitMQ Stream 确认落盘后才返回 `202 ACCEPTED`；确认超时返回 `503 UNKNOWN` 并要求客户端保留原 `requestId` 重试或查询，避免重复扣减。
- **单活跃消费者与防脑裂**：消费者接管时在控制行锁内递增数据库 `consumer_fence`（消费者授权编号），并从 `processed_offset + 1` 续跑；旧消费者持有失效编号时直接停止提交。
- **排空与状态恢复**：管理员暂停或移除时先关闭新登记并追加 `BARRIER` 屏障命令，消费到屏障后进入 `PAUSED` / `DISABLING`；恢复时推进 `generation` 并按 MySQL 实时余量重建缓存。

### 2. MySQL 并发锁与候补一致性
- **统一加锁顺序**：预约、取消、候补申请/转正/清理、活动修改与热点消费均按 `活动锁 → 场次锁 → 订单/候补/控制行锁` 的固定顺序加锁，避免交叉死锁。
- **无效队首自动清理**：普通与热点候补转正均在事务内复核队首账号启用状态及重复预约；已禁用或异常队首会被标记为 `FAILED` 并顺延下一位，避免单条异常记录阻塞整个场次。
- **热点场次隔离**：普通候补扫描 SQL 直接排除活跃热点场次，普通预约/候补接口也在场次锁内校验隔离状态，避免双路径竞争同一场次库存。

### 3. Outbox 可靠异步与死信闭环
- **发布与业务解耦**：`outbox_event` 拆分记录 `publish_status`（Broker 确认状态）与业务 `status`（`PENDING`/`DONE`/`DEAD`）。业务完成后自动终止后续发布重试，同时允许同一次尝试的合法迟到确认落库。
- **短事务发送与严格校验**：发布任务按短事务领取、事务外发送、短事务回写；载荷解析采用严格整数校验，损坏载荷直接收敛，不浪费退避重试。
- **死信归档与单事务恢复**：消费失败超出队列投递上限后归档至 `waitlist_allocation_failure`。管理员通过 `POST /api/admin/waitlist-failures/{eventId}/recover` 直接在单事务内校验归档证据、记录操作审计、复核候补分配并标记 `DONE`，审计表通过 `action` 列隔离三类人工操作的幂等边界。

### 4. 多级缓存与 Redis 故障安全
- **防旧值回填**：分类与活动详情采用版本化缓存及 Lua 原子失效，防止慢查询在变更提交后写回旧数据；热点活动详情使用 5 秒完整快照，Redis 不可用时公开查询直接回源 MySQL。
- **JWT 撤销数据安全**：撤销键与 `ready` 就绪标记落在同一槽位，认证时单次 `MGET` 联合校验。集群默认启用 AOF `always`、`noeviction`、`cluster-require-full-coverage` 并禁止副本自动提升；节点故障或标记缺失时，受保护接口返回 `503`，不放行状态不明的令牌；撤销数据丢失时通过轮换签名密钥并重建标记恢复。

## 目录结构

```text
localhub/
├── src/main/java/com/localhub/
│   ├── auth/             # 注册、登录、HS256 JWT、Refresh Token 轮换与 Redis 撤销
│   ├── activity/         # 活动管理、公开读缓存与热点详情快照
│   ├── activitysession/  # 场次管理与容量控制
│   ├── activitychange/   # 已发布活动重要变更快照与通知登记
│   ├── category/         # 分类管理与版本化缓存
│   ├── venue/            # 场馆管理
│   ├── reservation/      # 普通预约、取消与查询
│   ├── waitlist/         # 候补申请、转正、超时结算与消费死信恢复
│   ├── outbox/           # 站内通知处理、MQ 发布任务、监控与人工重试
│   ├── messaging/        # RabbitMQ 拓扑、发布器与消费者监听
│   ├── notification/     # 站内通知存储与已读状态
│   └── hotreservation/   # 热点预约写侧（按用户/管理端入口与接口/实现分层）
├── src/main/resources/
│   ├── db/mysql/schema.sql   # 完整表结构、索引、约束与触发器
│   ├── lua/                  # 缓存失效与热点预约 Lua 脚本
│   └── mapper/               # MyBatis XML 映射
├── scripts/              # Redis Cluster 启动脚本与热点预约隔离验收脚本
└── agent-service/        # 独立 Python BFF/Agent 扩展目录（与 Java 核心服务解耦）
```

## 快速启动

### 1. 环境准备

| 依赖 | 要求 |
| --- | --- |
| JDK / Maven | JDK 21、Maven 3.9+ |
| MySQL | MySQL 8.0+（本地验证使用 9.7） |
| Redis | Redis 8 Cluster（默认端口 `7001–7003`） |
| RabbitMQ | RabbitMQ 4.x（启用候补消息或热点 Stream 时需要） |

### 2. 初始化数据库与私有配置

在 MySQL 创建数据库 `localhub` 并执行 [schema.sql](src/main/resources/db/mysql/schema.sql)。

复制 [application-secret.example.yml](application-secret.example.yml) 为根目录下的 `application-secret.yml`（已被 Git 忽略），填入本机数据库密码、Base64 编码的 32 字节以上 JWT 密钥，以及启用 RabbitMQ 时的密码：

```yaml
LOCALHUB_DB_USERNAME: root
LOCALHUB_DB_PASSWORD: your-mysql-password
LOCALHUB_RABBITMQ_PASSWORD: your-rabbitmq-password
localhub:
  jwt:
    secret-base64: your-base64-secret-at-least-32-bytes
```

### 3. 启动 Redis Cluster 并初始化就绪标记

```powershell
.\scripts\start-local-redis-cluster.ps1
'SET localhub:auth:{auth-revocation}:ready 1 NX' | redis-cli -c -p 7001
```

需要隔离的三主三从集群做故障切换验收时，可传入 `-Replicas 1`（默认仍禁止自动提升，仅传 `-AllowReplicaFailover` 才启用自动升主）：

```powershell
# 公开缓存、普通候补、热点预约自动故障切换验收
.\scripts\start-local-redis-cluster.ps1 -FirstPort 7601 -Replicas 1 -AllowReplicaFailover `
  -DataDirectory (Join-Path $env:LOCALAPPDATA 'LocalHub/redis-failover-auto')

# JWT 撤销禁止自动提升验收
.\scripts\start-local-redis-cluster.ps1 -FirstPort 7701 -Replicas 1 `
  -DataDirectory (Join-Path $env:LOCALAPPDATA 'LocalHub/redis-failover-jwt')
```

### 4. 启动应用

`local` 配置启用下表全部功能。普通候补消息使用已有的 RabbitMQ（`5672`），热点预约使用独立的三节点 Stream（`5552–5554`），两者都使用 `localhub` 账号。首次准备 Stream 时，在 `scripts/local-stream/.env` 设置 `LOCALHUB_RABBITMQ_PASSWORD`（与私有配置相同）和 `LOCALHUB_STREAM_COOKIE`（自选随机长字符串，三个节点共用）。该文件由 Git 忽略。启动 Docker 后在项目根目录执行：

```powershell
docker compose --env-file scripts/local-stream/.env -f scripts/local-stream/compose.yml up -d --wait
```

本地样例为活动 `1808` / 场次 `6179`（直接预约）和活动 `2324` / 场次 `8243`（满额候补）。预约窗口以 MySQL 为准，截止后可通过管理接口更换热点名单。

```powershell
mvn spring-boot:run "-Dspring-boot.run.arguments=--spring.profiles.active=local --server.address=127.0.0.1"
```

启动后验证健康检查与公开接口：

```http
GET http://127.0.0.1:8080/actuator/health
GET http://127.0.0.1:8080/api/categories
GET http://127.0.0.1:8080/api/activities?pageNum=1&pageSize=12
```

### 5. 核心配置开关

默认配置见 [application.yml](src/main/resources/application.yml)，关键运行开关如下：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `localhub.waitlist.allocation.enabled` | `true` | 普通候补定时转正（每 5 秒） |
| `localhub.waitlist.maintenance.enabled` | `true` | 普通候补超时/取消清理（每 30 秒） |
| `localhub.outbox.processing.enabled` | `true` | 本地站内通知 Outbox 处理（每 5 秒） |
| `localhub.waitlist.capacity-events.enabled` | `false` | 取消预约时写入 RabbitMQ 名额事件 |
| `localhub.outbox.publication.enabled` | `false` | 启动 Outbox 发布任务（`workers` 支持 1–5） |
| `localhub.messaging.rabbitmq.allocation-consumer.enabled` | `false` | 启动候补主队列与死信归档消费者 |
| `localhub.hot-reservation.enabled` | `false` | 启用热点预约写侧（需三副本 RabbitMQ Stream） |
| `localhub.activity.detail-warmup.enabled` | `false` | 启用公开活动详情定时预热 |

## 核心接口一览

| 模块 | 代表接口 | 权限 |
| --- | --- | --- |
| 认证 | `POST /api/auth/register`、`POST /api/auth/login`、`POST /api/auth/refresh`、`POST /api/auth/refresh/logout`、`GET /api/auth/me`、`POST /api/auth/logout` | 公开 / 登录用户 |
| 公开查询 | `GET /api/categories`、`GET /api/venues`、`GET /api/activities`、`GET /api/activities/{id}` | 公开 |
| 预约与候补 | `POST /api/reservations`、`POST /api/reservations/{id}/cancel`、`POST /api/waitlists`、`POST /api/waitlists/{id}/cancel` | 登录用户 |
| 站内通知 | `GET /api/notifications`、`GET /api/notifications/unread-count`、`POST /api/notifications/{id}/read` | 登录用户 |
| 热点预约 | `POST /api/hot-sessions/{sessionId}/commands`、`GET /api/hot-sessions/{sessionId}/commands/{requestId}` | 登录用户 |
| 热点运维与诊断 | `PUT/DELETE /api/admin/hot-sessions/{sessionId}`、`POST .../pause\|resume`、`GET .../publish-backlog` | `ADMIN` |
| Outbox 与死信恢复 | `GET /api/admin/outbox-events/{eventId}`、`POST .../retry`、`GET /api/admin/waitlist-failures`、`POST /api/admin/waitlist-failures/{eventId}/recover` | `ADMIN` |

## 测试与实测验证

- **单元与 MVC 测试**：全仓 `mvn test` 共 **1,226 项**，零告警、零失败通过。
- **真实中间件集成验收**：
  - **Outbox 与候补链路**：真实 MySQL + RabbitMQ 验证 120 项集成用例，覆盖并发发布、确定性坏载荷收敛、死信归档与管理员单事务恢复。
  - **热点预约写侧**：独立 MySQL + 三节点 Redis Cluster + 三副本 RabbitMQ Stream 验证两实例接管、暂停屏障、Redis 丢键恢复与并发调参（`python scripts/run-hot-reservation-tests.py`）。
  - **Redis 三主三从故障切换**：真实六节点集群完成四组故障实测，覆盖公开缓存回源与重建、普通候补后台连续性、热点落后副本排空重建，以及 JWT 禁止自动提升下的 AOF 恢复与密钥轮换。

常用测试命令：

```powershell
# 全仓单元与 MVC 测试
mvn test

# 热点预约全链路隔离验证（自动启停独立 MySQL 副本、Redis Cluster 与三节点 RabbitMQ）
python scripts/run-hot-reservation-tests.py

# 定向集成测试示例
mvn "-Dtest=OutboxIT,WaitlistAllocationIT" test
mvn "-Dtest=ReservationCapacityEventIT,WaitlistAllocationListenerIT" test
mvn "-Dtest=LogoutIT,ActivityCategoryCacheIT" "-Dlocalhub.test.redis.isolated=true" test
```
