# LocalHub 城市活动预约系统

基于 **Java 21** 与 **Spring Boot 4.1.1** 构建的城市活动预约后端服务，支持普通预约、限额热点抢票、退票候补转正与消息通知，重点处理**单场次高并发库存竞争、异步状态收敛与跨存储一致性**；仓库同时包含基于 FastAPI、LangGraph 与 Hybrid RAG 的对话式智能助手子服务。

- **智能活动助手子项目（Agent + Hybrid RAG + 112 题检索评测）**：**[agent-service/README.md](agent-service/README.md)**
- **200 并发独立 HTTP 压测套件与 27 场次原始 CSV 数据**：**[benchmarks/http-hot-reservation/](benchmarks/http-hot-reservation/README.md)**

## 核心性能指标摘要

单机同口径对照实验（200 并发、2,000 名独立用户争抢 400 席，Hikari 连接池 `10`，Redis `appendfsync always` + RabbitMQ Stream 三副本，3 轮正式压测中位数）：

| 对比维度 | 普通同步预约 (`POST /api/reservations`) | 热点异步预约 (`POST /api/hot-sessions/...`) | 变化与工程取舍 |
| --- | ---: | ---: | --- |
| HTTP 入口吞吐量（含满额拒绝） | 520.83 req/s | **4,573.49 req/s** | `8.78×`（入口请求快速准入/分流） |
| 全量请求响应 `P95` / 获准 400 单 `P95` | 1,505.16 ms / 1,554.38 ms | **66.16 ms / 84.85 ms** | `-95.6%` / `-94.5%` |
| InnoDB 行锁等待次数 | 1,999 次 | **18 次** | `-99.1%`（显著缓解单场次行锁排队） |
| **400 单全部写入 MySQL 耗时** | **3.06 s** | **4.65 s** | **`+52.0%`**（单活顺序落库换取入口平稳） |
| 超卖 / 重复有效订单 | 0 / 0 | **0 / 0** | 含同账号 50 并发与重放专项对账通过 |

## 系统架构图

```mermaid
%%{init: {"flowchart": {"wrappingWidth": 360}}}%%
flowchart TB
    Client["HTTP 客户端<br/>Vue 3 主站"] --> Java["Spring Boot 核心服务<br/>(端口 8080)"]
    ChatClient["智能助手交互页<br/>(SSE 流式)"] --> BFF["FastAPI 同源 BFF<br/>(端口 8000)"]

    BFF --> Graph["LangGraph 状态图"]
    BFF -- "用户显式确认/拒绝" --> AgentLedger["Agent 待确认账本<br/>(agentaction)"]
    Graph -- "只读查询工具<br/>prepare_action" --> Java
    Graph -- "search_rules" --> HybridRAG["Hybrid RAG 混合检索<br/>(BM25 + Qdrant + RRF + 重排)"]

    Java --> Auth["身份认证与会话撤销<br/>(双 Token + Redis 同槽)"]
    Java --> Normal["普通预约与候补转正"]
    Java --> Hot["热点预约受理与维护"]
    Java --> RuleGov["规则不可变版本治理<br/>(ruledocument)"]
    Java --> AgentLedger

    Normal --> MySQL[("MySQL 业务权威库")]
    Normal --> Outbox["Transactional Outbox"]
    Outbox --> RabbitMQ["RabbitMQ 普通队列<br/>(AMQP 5672 / 死信归档)"]

    Hot --> Redis[("Redis 8 Cluster<br/>(Lua 同槽预占)")]
    Hot --> Stream["RabbitMQ Stream<br/>(5552–5554 三副本)"]
    Stream --> Consumer["单活顺序消费者<br/>(consumer_fence)"]
    Consumer --> MySQL
    Hot -. "拉取未同步结果<br/>批量回写同步标记" .-> MySQL
    Hot -. "逐条 Lua 结算<br/>预占与终态" .-> Redis

    Auth --> Redis
    RuleGov --> MySQL
    RuleGov -. "事务外增量向量同步" .-> HybridRAG
```

## 核心技术设计与源码索引

| 模块与设计要点 | 核心实现源码 |
| --- | --- |
| **热点预约原子预占与 Stream 确定性受理**：同槽 5 键 Lua 预占库存，三副本 Stream 确认落盘后记录 `accepted:<requestId>` 并返回 `202`；超时返回 `503 UNKNOWN` 保留原号重查。 | [`HotReservationServiceImpl.java`](src/main/java/com/localhub/hotreservation/service/impl/HotReservationServiceImpl.java)、[`src/main/resources/lua/`](src/main/resources/lua/) |
| **单活防脑裂、排空屏障与状态维护**：消费者接管递增控制行 `consumer_fence`；定时任务拉取未同步结果逐条执行 Redis Lua 结算后批量更新 MySQL 同步标记，并按批推进候补补位。 | [`HotSessionLifecycleServiceImpl.java`](src/main/java/com/localhub/hotreservation/service/impl/HotSessionLifecycleServiceImpl.java)、[`HotSessionMaintenanceServiceImpl.java`](src/main/java/com/localhub/hotreservation/service/impl/HotSessionMaintenanceServiceImpl.java) |
| **候补防插队、Outbox 解耦与死信单事务恢复**：固定 `活动 → 场次 → 订单/候补` 加锁顺序，有等待候补时禁止直约；候补转正同事务写订单与 `outbox_event`，支持死信归档后单事务审计恢复。 | [`ReservationServiceImpl.java`](src/main/java/com/localhub/reservation/service/impl/ReservationServiceImpl.java)、[`WaitlistAllocationServiceImpl.java`](src/main/java/com/localhub/waitlist/service/impl/WaitlistAllocationServiceImpl.java) |
| **双 Token 复用撤销与 Agent 待确认操作账本**：旧刷新令牌复用即撤销该次登录家族链，Redis 同槽 `MGET` 校验撤销键与 `ready` 标记；提供 5 分钟有效期待确认账本及规则事务外向量同步。 | [`RefreshTokenServiceImpl.java`](src/main/java/com/localhub/auth/service/impl/RefreshTokenServiceImpl.java)、[`AgentActionServiceImpl.java`](src/main/java/com/localhub/agentaction/service/impl/AgentActionServiceImpl.java) |

## 热点预约时序图与真实接口示例

```mermaid
sequenceDiagram
    participant C as 客户端
    participant S as Spring Boot (Web)
    participant R as Redis Cluster ({sessionId} 同槽)
    participant M as RabbitMQ Stream (3 副本)
    participant Consumer as 单活顺序消费者
    participant Maint as 定时维护任务
    participant D as MySQL

    C->>S: POST /api/hot-sessions/6179/commands (requestId, RESERVE)
    S->>D: 校验 JWT auth_version 与热点控制态 (只读)
    S->>R: Lua 原子校验重复申请并扣减预占额度
    R-->>S: 预占成功 (写入 requests / users / publish-pending)
    S->>M: 追加预约命令并等待三副本持久化确认
    M-->>S: Publisher Confirm 落盘确认
    S->>R: Lua 记录发布确认标记 (accepted:<requestId>)
    S-->>C: HTTP 202 Accepted (status: ACCEPTED)

    M->>Consumer: 按 offset 顺序消费命令
    Consumer->>D: 校验 consumer_fence，单事务写订单<br/>+ hot_command_result(redis_synced=0) + outbox_event

    Maint->>D: 查询 redis_synced=0 的待同步结果
    loop 逐条处理当前代次结果
        Maint->>R: Lua 结算预占及最终状态 (清理 accepted/done 临时标记)
    end
    Maint->>D: 批量更新已结算记录 redis_synced=1 (单轮上限 256 条)

    C->>S: GET /api/hot-sessions/6179/commands/{requestId}
    S-->>C: HTTP 200 OK (status: SUCCEEDED, businessId: orderId)
```

本地 `local` 配置默认将场次 `6179`（直接预约样例，剩余 50 席）与 `8243`（满额候补样例）注册为热点场次，真实请求与响应结构如下（参照 [`ApiResponse.java`](src/main/java/com/localhub/common/response/ApiResponse.java) 与 [`HotCommandResponse.java`](src/main/java/com/localhub/hotreservation/dto/HotCommandResponse.java)）：

```http
### 1) 向已进入 READY 状态的本地热点场次 6179 提交抢票请求
POST /api/hot-sessions/6179/commands
Authorization: Bearer <access_token>
Content-Type: application/json

{"requestId": "6f8c2a10-7b4d-4e9a-9c3b-12a4f5e6d701", "type": "RESERVE"}

### 立即返回 HTTP 202（业务状态码 code=200，status=ACCEPTED）
HTTP/1.1 202 Accepted
{"code": 200, "message": "success", "data": {"requestId": "6f8c2a10-7b4d-4e9a-9c3b-12a4f5e6d701", "status": "ACCEPTED", "businessId": null, "reason": null}}

### 2) 查询命令执行结果（顺序消费者落库后返回新生成的订单 ID）
GET /api/hot-sessions/6179/commands/6f8c2a10-7b4d-4e9a-9c3b-12a4f5e6d701
HTTP/1.1 200 OK
{"code": 200, "message": "success", "data": {"requestId": "6f8c2a10-7b4d-4e9a-9c3b-12a4f5e6d701", "status": "SUCCEEDED", "businessId": 65012, "reason": null}}
```

## 性能实验与异常场景详情

### 1. 50 / 100 / 200 并发梯度对照结果（3 轮正式中位数）

完整客户端、并行采样编排脚本及 27 场次原始 CSV 见 [`benchmarks/http-hot-reservation/`](benchmarks/http-hot-reservation/README.md)：

| 并发档位与方案 | HTTP 入口吞吐 (req/s) | 全量 P95 (ms) | 获准 400 单 P95 (ms) | InnoDB 行锁等待 (次) | 400 单全落库耗时 (s) |
| --- | ---: | ---: | ---: | ---: | ---: |
| 50 并发 · 同步直写 | 517.17 | 382.98 | 435.78 | 1,999 | 3.05 |
| 50 并发 · 热点异步 | **3,491.76** | **28.40** | **31.45** | **17** | 4.30 |
| 100 并发 · 同步直写 | 535.36 | 729.15 | 742.80 | 1,999 | 2.90 |
| 100 并发 · 热点异步 | **4,438.04** | **42.21** | **52.37** | **17** | 4.50 |
| 200 并发 · 同步直写 | 520.83 | 1,505.16 | 1,554.38 | 1,999 | 3.06 |
| 200 并发 · 热点异步 | **4,573.49** | **66.16** | **84.85** | **18** | **4.65** |

### 2. 同账号 50 并发重复提交与幂等重放实验（场次容量 10）

| 实验编号 | 并发异常场景 | HTTP 响应分布 | 最终有效订单 | 剩余容量 | Redis 残留预占 |
| --- | --- | --- | ---: | ---: | ---: |
| `C1-A` | 普通预约：同一用户 50 线程并发请求同一场次 | 1 次 `200 CONFIRMED` + 49 次 `409 重复预约` | **1** | **9** | — |
| `C1-B` | 热点预约：同一用户携带 50 个不同 `requestId` 并发请求 | 1 次 `202 ACCEPTED` + 49 次 `409 USER_PENDING` | **1** | **9** | **0** |
| `C2-B` | 热点预约：同一用户携带相同 `requestId` 50 线程并发重放 | 50 次 `202 ACCEPTED`（收敛为 1 条 `SUCCEEDED` 命令与 1 条 Outbox） | **1** | **9** | **0** |

### 3. 128 线程异步状态回写与候补补位调优（[`HotReservationIT.java`](src/test/java/com/localhub/hotreservation/HotReservationIT.java)）

测试分别衡量：① 128 线程并发提交 1,040 条热点命令后全部同步回 Redis 的耗时；② **在预置 16 个空余名额、32 名候补用户的独立场次下**，从预热开始直至 16 人全部完成候补补位的耗时（3 轮中位数）：

| 实验阶段 | 版本与配置说明 | 维护间隔 | 单轮同步标记回写上限 | 单次维护补位上限 | 1,040 条回写耗时 | 16 席候补补满耗时 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 调优前 (`Before`) | `80fd54a` 基线封版前的初始参数对照记录 | 1,000 ms | 100 条 | 单笔 | 16.73 s | 16.43 s |
| 调优后 (`After`) | 同负载参数调优对照实验记录 | 250 ms | 256 条 | 8 单 | **7.51 s** (`-55.1%`) | **0.84 s** (`-94.9%`) |
| 当前默认配置 | 公开分支 `80fd54a`–当前 `HEAD`（[`application.yml`](src/main/resources/application.yml)） | 150 ms | 256 条 | 8 单 | — | — |

## 快速启动（干净环境从零搭建）

依赖环境：**JDK 21、Maven 3.9+、MySQL 8.0+（实测 9.7）、Redis 8（含 `redis-cli`）、Docker 与 Python 3.10+**。

### 1. 配置本地凭据并初始化数据库

复制 [`application-secret.example.yml`](application-secret.example.yml) 为 `application-secret.yml`（已被 Git 忽略），填入本机 MySQL 密码、RabbitMQ 密码与 32 字节以上 Base64 JWT 密钥：

```powershell
Copy-Item application-secret.example.yml application-secret.yml

# 方式 A（推荐，用于集成测试与压测复现）：初始化独立的 localhub_seed 基线库（默认保护已有数据，非空库拒绝覆盖）
python scripts/seed-baseline-data.py

# 方式 B（全新空机首次启动本地开发主库 localhub）：在空的 localhub 库建表并写入演示/基线数据
python scripts/seed-baseline-data.py --schema localhub
```

### 2. 启动 Redis Cluster、普通 RabbitMQ（5672）与热点 Stream（5552–5554）

`local` 配置同时开启了普通候补 AMQP 消息队列（`127.0.0.1:5672`）与热点预约三副本 Stream 集群（`127.0.0.1:5552–5554`），两者均使用与 `application-secret.yml` 一致的账号 `localhub` 与密码：

```powershell
# 1) 启动三主节点 Redis Cluster（7001–7003）并写入 JWT 撤销就绪标记
.\scripts\start-local-redis-cluster.ps1
'SET localhub:auth:{auth-revocation}:ready 1 NX' | redis-cli -c -p 7001

# 2) 启动普通 RabbitMQ AMQP 实例（映射 5672 端口，密码与 LOCALHUB_RABBITMQ_PASSWORD 一致）
docker run -d --name localhub-rabbitmq -p 5672:5672 -p 15672:15672 `
  -e RABBITMQ_DEFAULT_USER=localhub -e RABBITMQ_DEFAULT_PASS=<your-rabbitmq-password> rabbitmq:4.0-management

# 3) 启动三节点 RabbitMQ Stream 集群（首次运行先在 scripts/local-stream/.env 配置密码与随机长 Cookie）
docker compose --env-file scripts/local-stream/.env -f scripts/local-stream/compose.yml up -d --wait

# 4) 启动 Spring Boot 服务（127.0.0.1:8080）
mvn spring-boot:run "-Dspring-boot.run.arguments=--spring.profiles.active=local --server.address=127.0.0.1"
```

### 3. 验证与压测复现命令

```powershell
# 全仓 1,466 项离线单元与 MVC 测试
mvn test

# 三节点隔离环境热点预约全链路集成验收（共 82 项，自动克隆临时库、启停容器并清理）
python scripts/run-hot-reservation-tests.py

# 200 并发独立 HTTP 压测套件：先跑冒烟校验 ADMIN JWT 与热点 READY，再跑完整 27 场次矩阵（uv 自动加载脚本内联依赖）
mvn package -DskipTests
uv run --no-project benchmarks/http-hot-reservation/run_benchmark.py --source-schema localhub_seed --smoke-only
uv run --no-project benchmarks/http-hot-reservation/run_benchmark.py --source-schema localhub_seed
```

## 已知边界与技术取舍

- **入口响应延迟与总落库耗时的权衡**：热点异步方案将 200 并发请求响应 P95 从 `1,505.16 ms` 降至 `66.16 ms`，数据库行锁等待次数减少约 `99.1%`（`1,999 → 18` 次）；但单活消费者需顺序写订单、`hot_command_result` 与确认 `outbox_event`，400 单全部落库耗时由 `3.06 s` 增至 `4.65 s`——以约 `1.59 s` 的后台收敛延迟换取高峰期入口低延迟与数据库稳定。
- **热点 HTTP 入口仍包含轻量只读查询**：每次请求在 Lua 准入前仍执行 JWT `auth_version` 校验及热点控制态/历史结果只读查询，叠加本机共用 CPU 与磁盘同步刷盘，压测数据仅用于同环境架构方案对照，不代表分布式多机生产容量上限。
- **环境范围**：当前项目与实验均在本地及 Docker 容器集群下验证，暂未进行公网部署。
