# LocalHub 城市活动预约系统

基于 **Java 21** 与 **Spring Boot 4.1.1** 构建的城市活动预约后端系统，围绕普通预约、限额热点抢票、退票候补转正与站内消息通知展开，重点解决**单场次高并发库存竞争、异步状态收敛与跨存储数据一致性**问题；仓库同时包含基于 FastAPI、LangGraph 与 Hybrid RAG 的对话式智能助手子服务。

- **智能活动助手子项目文档（Agent + Hybrid RAG + 112 题检索评测）**：**[agent-service/README.md](agent-service/README.md)**
- **200 并发独立 HTTP 压测客户端与 27 场次原始 CSV 数据**：**[benchmarks/http-hot-reservation/](benchmarks/http-hot-reservation/README.md)**

## 技术栈

| 分类 | 技术选型 |
| --- | --- |
| 核心框架与安全 | Java 21、Spring Boot 4.1.1、Spring Security（OAuth2 Resource Server / HS256 JWT / Refresh Token 轮换） |
| 数据与缓存控制 | MySQL 8.0+（实测 9.7）、MyBatis-Plus 3.5.17、Redis 8 Cluster（Hash Tag 同槽 + 9 份 Lua 脚本） |
| 异步消息与流 | RabbitMQ 4.x（Spring AMQP 队列 + `stream-client` 1.13.1 三副本追加写日志） |
| 工程与扩展服务 | Maven、JUnit、Docker Compose；Python 3.12+ / FastAPI / LangGraph / Qdrant（[`agent-service/`](agent-service/README.md)） |

## 核心工程亮点与源码索引

| 核心问题与设计方案 | 关键实现源码 |
| --- | --- |
| **热点预约三段式写侧与单活防脑裂**：每个热点场次以 Redis Cluster 同槽 5 键 + Lua 原子预占名额，经 RabbitMQ Stream 三副本确认后才返回 `202 ACCEPTED`（超时返回 `503 UNKNOWN` 保留原 `requestId` 重试）；消费者接管时在控制行锁内递增 `consumer_fence` 并按 `processed_offset + 1` 续跑，支持 `BARRIER` 屏障在线暂停排空与恢复切代。 | [`HotReservationServiceImpl.java`](src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java)<br>[`HotSessionLifecycleServiceImpl.java`](src/main/java/com/localhub/hotreservation/service/impl/HotSessionLifecycleServiceImpl.java)<br>[`src/main/resources/lua/`](src/main/resources/lua/) |
| **异步结果批量回写与退票候补补位**：针对消费落库后 Redis 状态同步积压与退票空位补位延迟，由定时维护服务批量回写 MySQL 同步标记、补发超时未确认命令，并按单轮上限批量推进候补用户转正。 | [`HotSessionMaintenanceServiceImpl.java`](src/main/java/com/localhub/hotreservation/service/impl/HotSessionMaintenanceServiceImpl.java) |
| **候补防插队、Outbox 一致性与死信恢复**：全链路遵循 `活动锁 → 场次锁 → 订单/候补行锁` 固定加锁顺序；存在 `WAITING` 候补队列时拒绝普通直约插队；候补转正在同一本地事务内创建订单、更新状态并写入 `outbox_event`（拆分 `publish_status` 与业务 `status`），超限死信归档后支持管理员单事务审计恢复。 | [`ReservationServiceImpl.java`](src/main/java/com/localhub/reservation/service/impl/ReservationServiceImpl.java)<br>[`WaitlistAllocationServiceImpl.java`](src/main/java/com/localhub/waitlist/service/impl/WaitlistAllocationServiceImpl.java) |
| **双 Token 复用检测、Agent 待确认账本与规则版本治理**：刷新令牌严格单次轮换，命中家族历史哈希即撤销整条登录家族，JWT 鉴权通过 Redis 同槽 `MGET` 联合校验撤销键与 `ready` 标记（未就绪默认拒绝）；提供 5 分钟有效期待确认操作账本（兼容普通同步成单与热点 `202 EXECUTING` 幂等续传）及事务外向量同步的不可变规则版本管理。 | [`RefreshTokenServiceImpl.java`](src/main/java/com/localhub/auth/service/impl/RefreshTokenServiceImpl.java)<br>[`AgentActionServiceImpl.java`](src/main/java/com/localhub/agentaction/service/impl/AgentActionServiceImpl.java) |

## 性能压测与并发异常验证摘要

### 1. 普通同步预约 vs 热点异步预约同口径 HTTP 对照压测

- **固定测试规格**：单机 Windows 11（i9-14900HX / 32 GiB），OpenJDK 21、MySQL 9.7（`innodb_flush_log_at_trx_commit=1`、`sync_binlog=1`）、3 主节点 Redis Cluster（`appendfsync always`）、3 节点 RabbitMQ Stream（3 副本）；Spring Boot 单实例（Tomcat `max-threads=200`、Hikari `maximum-pool-size=10`），独立 Java 21 HTTP/1.1 Keep-Alive 客户端（源码与原始 CSV 见 [`benchmarks/http-hot-reservation/`](benchmarks/http-hot-reservation/README.md)）。
- **负载与统计口径**：全链路携带真实 JWT 经完整验签与 Redis 撤销校验，每轮由 **2,000 名独立用户争抢同一场次 400 个席位**，每档并发交叉执行 1 轮预热 + 3 轮正式测试取中位数：

| 并发档位与方案 | HTTP 入口吞吐 (req/s) | 接口响应 P95 (ms) | 获准 400 单 P95 (ms) | InnoDB 行锁等待 (次) | 400 单全部落库耗时 (s) |
| --- | ---: | ---: | ---: | ---: | ---: |
| 50 并发 · 同步直写 (`POST /api/reservations`) | 517.17 | 382.98 | 435.78 | 1,999 | 3.05 |
| 50 并发 · 热点异步 (`POST /api/hot-sessions/...`) | **3,491.76** | **28.40** | **31.45** | **17** | 4.30 |
| 100 并发 · 同步直写 | 535.36 | 729.15 | 742.80 | 1,999 | 2.90 |
| 100 并发 · 热点异步 | **4,438.04** | **42.21** | **52.37** | **17** | 4.50 |
| 200 并发 · 同步直写 | 520.83 | 1,505.16 | 1,554.38 | 1,999 | 3.06 |
| 200 并发 · 热点异步 | **4,573.49** | **66.16** | **84.85** | **18** (`-99.1%`) | **4.65** (`+52.0%`) |

### 2. 同账号 50 并发重复请求与幂等重放异常测试（场次初始容量 10）

| 实验编号 | 异常并发场景 | HTTP 响应分布 | 最终有效订单 | 剩余容量 | Redis 残留预占 | 对账结论 |
| --- | --- | --- | ---: | ---: | ---: | --- |
| `C1-A` | 普通预约接口：同一用户 50 线程并发抢同一场次 | 1 次 `200 CONFIRMED` + 49 次 `409 重复预约` | **1** | **9** | — | 0 超卖 / 0 重复有效单 |
| `C1-B` | 热点异步接口：同一用户携带 50 个不同 `requestId` 并发提交 | 1 次 `202 ACCEPTED` + 49 次 `409 USER_PENDING` | **1** | **9** | **0** | 0 超卖 / 0 重复有效单 |
| `C2-B` | 热点异步接口：同一用户携带相同 `requestId` 50 线程并发重放 | 50 次 `202 ACCEPTED`（收敛为 1 条 `SUCCEEDED` 命令与 1 条 Outbox） | **1** | **9** | **0** | 幂等收敛 / 0 重复有效单 |

### 3. 128 线程异步状态回写与候补补位调优记录

在 [`HotReservationIT`](src/test/java/com/localhub/hotreservation/HotReservationIT.java) 的 128 线程 Service 层负载（1,040 条热点命令 + 16 席退票触发候补补位，3 轮中位数）下，参数调整前后对照及代码版本对应关系如下：

| 实验阶段 | 代码版本说明 | 维护调度间隔 | 单轮同步标记回写上限 | 单次维护补位上限 | 1,040 条回写 Redis 耗时 | 16 席候补补满耗时 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 调优前 (`Before`) | `80fd54a` 基线封版前的初始参数对照记录 | 1,000 ms | 100 条 | 单笔 | 16.73 s | 16.43 s |
| 调优后 (`After`) | 同负载参数调优对照实验记录 | 250 ms | 256 条 | 8 单 | **7.51 s** (`-55.1%`) | **0.84 s** (`-94.9%`) |
| 当前默认配置 | 公开分支 `80fd54a`–当前 `HEAD`（[`application.yml`](src/main/resources/application.yml)） | 150 ms | 256 条 | 8 单 | — | — |

> 注：`scripts/run-hot-reservation-tests.py --benchmark before|after` 中的参数仅用于区分输出日志标签，当前公开分支默认运行在调优后的批量实现与 `150 ms` 配置上；若需对比不同维护间隔，可通过 `--localhub.hot-reservation.maintenance-interval-ms` 覆盖运行参数。

## 系统架构与核心业务时序

### 1. 整体逻辑架构

```mermaid
flowchart TB
    Client["HTTP 客户端 / Vue 3 主站"] --> Java["Spring Boot 核心服务 (8080)"]
    ChatClient["智能助手交互页 (SSE)"] --> BFF["FastAPI 同源 BFF (8000)"]

    BFF --> Graph["LangGraph 状态图"]
    BFF -- "用户显式确认 / 拒绝" --> AgentLedger["Agent 待确认操作账本 (agentaction)"]
    Graph -- "只读查询 / prepare_action" --> Java
    Graph -- "search_rules" --> HybridRAG["Hybrid RAG (BM25 + Qdrant + RRF + Rerank)"]

    Java --> Auth["身份认证 (双 Token + Redis 同槽撤销)"]
    Java --> Normal["普通预约与候补转正"]
    Java --> Hot["热点预约三段式写侧"]
    Java --> RuleGov["规则不可变版本治理 (ruledocument)"]
    Java --> AgentLedger

    Normal --> MySQL[("MySQL 业务权威库")]
    Normal --> Outbox["Transactional Outbox"]
    Outbox --> RabbitMQ["RabbitMQ (AMQP 队列 / 死信归档)"]

    Hot --> Redis[("Redis 8 Cluster (Lua 同槽预占)")]
    Hot --> Stream["RabbitMQ Stream (三副本持久化)"]
    Stream --> Consumer["单活顺序消费者 (consumer_fence)"]
    Consumer --> MySQL
    MySQL -. "定时批量回写同步标记与候补补位" .-> Redis

    Auth --> Redis
    RuleGov --> MySQL
    RuleGov -. "事务外增量向量同步" .-> HybridRAG
```

### 2. 热点场次抢票完整时序与接口载荷示例

```mermaid
sequenceDiagram
    participant C as 客户端
    participant S as Spring Boot (Web/Maintenance)
    participant R as Redis Cluster ({sessionId} 同槽)
    participant M as RabbitMQ Stream (3 副本)
    participant Consumer as 单活顺序消费者
    participant D as MySQL

    C->>S: POST /api/hot-sessions/5371/commands (requestId, RESERVE)
    S->>D: 校验 JWT auth_version 与热点场次控制态 (只读)
    S->>R: Lua 原子校验重复申请并扣减可用预占额度
    R-->>S: 预占成功 (写入 requests / users / publish-pending)
    S->>M: 追加预约命令并等待三副本持久化确认
    M-->>S: Publisher Confirm 落盘确认
    S->>R: Lua 推进命令状态至 INFLIGHT
    S-->>C: HTTP 202 ACCEPTED (status: ACCEPTED)

    M->>Consumer: 按 offset 顺序拉取命令
    Consumer->>D: 校验 consumer_fence，单事务写 reservation_order + hot_command_result(redis_synced=0) + outbox_event
    S->>D: 定时维护任务扫描 redis_synced=0 结果 (批量 <=256 条)
    S->>R: Lua 结算最终状态 (SETTLED) 并批量回写 MySQL redis_synced=1

    C->>S: GET /api/hot-sessions/5371/commands/{requestId}
    S-->>C: HTTP 200 OK (status: SUCCEEDED, businessId: orderId)
```

典型接口交互载荷与状态迁移：

```http
### 1) 提交热点抢票命令
POST /api/hot-sessions/5371/commands
Authorization: Bearer <access_token>
Content-Type: application/json

{"requestId": "6f8c2a10-7b4d-4e9a-9c3b-12a4f5e6d701", "type": "RESERVE"}

### 立即返回 202（Redis 已原子预占 + Stream 三副本已确认落盘）
HTTP/1.1 202 Accepted
{"code": 0, "message": "success", "data": {"sessionId": 5371, "requestId": "6f8c2a10-7b4d-4e9a-9c3b-12a4f5e6d701", "status": "ACCEPTED"}}

### 2) 轮询命令终态（单活消费者落库后返回关联订单 ID）
GET /api/hot-sessions/5371/commands/6f8c2a10-7b4d-4e9a-9c3b-12a4f5e6d701
HTTP/1.1 200 OK
{"code": 0, "message": "success", "data": {"sessionId": 5371, "requestId": "6f8c2a10-7b4d-4e9a-9c3b-12a4f5e6d701", "status": "SUCCEEDED", "businessId": 65012}}
```

## 从零干净环境快速启动与测试复现

无需任何私有存量数据库，在一台具备 **JDK 21、Maven 3.9+、MySQL 8.0+、Redis 8（含 `redis-cli`）、Docker 与 Python 3.10+** 的干净机器上即可完整重建并复现：

### 1. 配置本地凭据模板并一键初始化数据库（建表 + 模拟测试数据）

复制 [`application-secret.example.yml`](application-secret.example.yml) 为根目录下的 `application-secret.yml`（已被 Git 忽略），填入本机 MySQL 密码、RabbitMQ 密码与 32 字节以上 Base64 JWT 密钥，随后执行零依赖种子生成脚本（自动执行 [`schema.sql`](src/main/resources/db/mysql/schema.sql) 并按固定随机种子生成 `4,505` 名测试用户、示例场次 `6179/8243` 及压测基线场次 `5371/5375`）：

```powershell
Copy-Item application-secret.example.yml application-secret.yml
python scripts/seed-baseline-data.py
```

### 2. 启动 Redis Cluster、RabbitMQ Stream 与 Spring Boot 服务

```powershell
# 启动本地三主节点 Redis Cluster（7001–7003）并写入 JWT 撤销存储就绪标记
.\scripts\start-local-redis-cluster.ps1
'SET localhub:auth:{auth-revocation}:ready 1 NX' | redis-cli -c -p 7001

# 如需启用热点 Stream（5552–5554），在 scripts/local-stream/.env 配置密码与 Cookie 后启动
docker compose --env-file scripts/local-stream/.env -f scripts/local-stream/compose.yml up -d --wait

# 启动 Java 核心服务（127.0.0.1:8080）
mvn spring-boot:run "-Dspring-boot.run.arguments=--spring.profiles.active=local --server.address=127.0.0.1"
```

### 3. 核心接口冒烟、自动化测试与压测复现命令

```powershell
# 1) 公开接口与健康冒烟检查
curl http://127.0.0.1:8080/actuator/health
curl "http://127.0.0.1:8080/api/activities?pageNum=1&pageSize=5"

# 2) 运行全仓 1,466 项单元与 MVC 测试（无需外部中间件）
mvn test

# 3) 运行三节点隔离环境热点预约全链路集成测试（自动克隆临时库、启停容器并清理）
python scripts/run-hot-reservation-tests.py

# 4) 复现 50 / 100 / 200 并发同口径 HTTP 压测矩阵（详见 benchmarks/http-hot-reservation/README.md）
mvn package -DskipTests
python benchmarks/http-hot-reservation/run_benchmark.py

# 5) 单独清理任意临时测试数据库（默认保护主库 localhub）
python scripts/seed-baseline-data.py --schema localhub_test_tmp --drop-schema
```

## 目录结构

```text
localhub/
├── src/main/java/com/localhub/
│   ├── auth/             # 注册登录、HS256 JWT、Refresh Token 轮换复用检测与 Redis 同槽撤销
│   ├── activity/         # 活动管理、版本化公开读缓存与 5 秒热点详情快照
│   ├── activitysession/  # 场次排期与容量控制
│   ├── reservation/      # 普通预约（候补防插队校验）、取消与查询
│   ├── waitlist/         # 候补排队、自动顺延转正、超时清理与死信单事务恢复
│   ├── outbox/           # Transactional Outbox 发布任务、状态解耦与人工重试
│   ├── hotreservation/   # 热点预约三段式写侧、单活 Stream 消费、批量回写与排空切代
│   ├── agentaction/      # Agent 5 分钟待确认操作账本与普通/热点确认状态机
│   └── ruledocument/     # 平台规则不可变递增版本管理与事务外向量同步任务
├── src/main/resources/
│   ├── db/mysql/schema.sql   # 22 张表结构、生成列唯一约束、外键与触发器
│   └── lua/                  # 缓存失效与热点预约 9 份原子 Lua 脚本
├── scripts/              # 空库种子数据生成、基线克隆、Redis Cluster 与隔离测试启动脚本
├── benchmarks/           # 独立 Java 21 HTTP 压测客户端、自动化编排器与 27 场次原始 CSV
├── frontend/             # Vue 3 + TypeScript + Vite 前后端分离主站
└── agent-service/        # Python FastAPI + LangGraph + Hybrid RAG 智能活动助手（详见子目录 README）
```

## 已知边界与技术取舍

- **入口响应延迟与总落库耗时的权衡**：200 并发下同步预约返回 `200 CONFIRMED` 代表订单已落库，但 2,000 个请求争抢同一行锁并挤占 10 连接池，导致接口响应 P95 达 `1,505 ms`；热点方案在 Redis 预占并经三副本 Stream 确认后立即返回 `202 ACCEPTED`（接口响应 P95 `66 ms`，**数据库行锁等待次数减少约 99.1%，从 `1,999` 次降至 `18` 次，显著缓解热点场次行锁竞争**），后台单活消费者需顺序写订单、`hot_command_result` 与确认 `outbox_event`，因此 400 单全部落库耗时由 `3.06 s` 增至 `4.65 s`——以约 `1.59 s` 的后台收敛延迟换取高峰期入口响应稳定。
- **热点 HTTP 入口并非零数据库访问**：每次请求在 Lua 准入前仍执行 JWT `auth_version` 校验及热点控制态/历史结果只读查询，叠加本机共用 CPU 与磁盘同步刷盘（`appendfsync always` / `innodb_flush_log_at_trx_commit=1`），100 → 200 并发已接近单机单实例吞吐拐点；压测数据用于同环境架构对照，不等同于多机生产集群容量上限。
- **运行环境说明**：当前系统与压测均在本地开发环境及 Docker 容器化中间件集群下完成验证，暂未部署公网云服务器与真实线上流量。
