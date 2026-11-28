# LocalHub Agent 服务契约（Day 1 / M0）

本文件是 M1–M5 的接口和二审基线。浏览器通过 FastAPI 同源访问，Java Core 持有业务事实和操作账本。P0 交付普通预约与候补闭环、Dense RAG、固定评测和精简 Trace。Day 10 闸门之后，P1 优先交付取消预约、取消候补、热点路径和真实三节点联调。Day 1 可运行的接口是两个健康端点，其余路由按后续阶段实现。认证与确认以本文的方案 A 为准，覆盖学习路线中较早的浏览器 Bearer 示例。

## 1. 本地拓扑

| 组件 | 默认地址或路径 | 职责 |
| --- | --- | --- |
| Java LocalHub Core | `http://127.0.0.1:8080` | 认证、预约与候补、操作账本 |
| Python `agent-service` | `http://127.0.0.1:8000` | 页面与同源 BFF、会话、SSE、检索 |
| Qdrant | `http://127.0.0.1:6333`，集合 `localhub_rules` | 公开规则向量及来源 |
| Redis Cluster | `127.0.0.1:7001`–`127.0.0.1:7003` | 供 Java 使用 |
| SQLite | `agent-service/data/agent_service.sqlite3` | 会话归属与 LangGraph 检查点，文件及同目录的 WAL 等数据由 Git 忽略 |

首版本地启动一个 Python worker。相对 SQLite 路径以 `agent-service/` 为基准。Python 从 Java HTTP API 读取业务数据，Java 无需为浏览器开启 CORS。

## 2. 同源认证与凭据边界

| FastAPI 路由 | 契约 |
| --- | --- |
| `POST /api/v1/auth/login` | 仅接受 JSON `{email, password}`，精确校验 `Origin` 后转发到 Java `POST /api/auth/login`。每次登录生成随机会话 ID 和 CSRF token，淘汰该浏览器旧会话。服务端内存保存 `session_id → {access_token, csrf_token, expires_at}`，过期时间以 Java 令牌为准。`200` 响应只给出 `{userId, displayName, expiresAt, csrfToken}`，并设置 `localhub_agent_session` Cookie（`HttpOnly; SameSite=Strict; Path=/`，host-only，HTTPS 环境加 `Secure`）。 |
| `GET /api/v1/auth/me` | 用 Cookie 定位本次会话，携带服务端 Bearer 实时请求 Java `GET /api/auth/me`，由 Java 检查签名、过期、撤销和账号版本。成功返回 `{id, email, displayName, avatarUrl, systemRole, csrfToken}`，支持页面刷新后重新取得 CSRF token。 |
| `POST /api/v1/auth/logout` | 校验会话、`Origin` 和 `X-CSRF-Token`，同步携带当前 Bearer 调 Java `POST /api/auth/logout`。撤销成功后清除内存会话与 Cookie，返回 `204`。Java 返回 `401` 时清除已失效会话，返回 `401`。Java 不可用时返回 `503` 并保留会话供用户重试撤销。 |

已登录的写请求都用同一校验规则，包括登出、创建会话、提交 SSE 消息、确认和拒绝。`Origin` 必须精确匹配 `ALLOWED_ORIGINS` 中的完整源（协议、主机、端口），拒绝缺失、`null` 和不匹配的源。`X-CSRF-Token` 必须匹配当前会话的 token。缺失或失效的会话返回 `401`，来源或 CSRF 校验失败返回 `403`。登录尚无会话，先以精确 `Origin` 校验登录写入。携带身份或 CSRF token 的响应使用 `Cache-Control: no-store`。

JWT 只存在于 BFF 的会话内存和该用户发往固定 Java API 的 `Authorization: Bearer …` 请求头中。浏览器 JavaScript 只拿到 CSRF token 与允许展示的账号资料。JWT、Cookie 和 CSRF token 均禁止进入 Prompt、工具参数、LangGraph Checkpoint、Trace 或日志。BFF 重启后浏览器需要重新登录，会话归属和对话记录仍可按账号恢复。方案沿用本地登录练习的 Cookie 思路。[_28_local_activity_login_api.py](../agent-learning/_28_local_activity_login_api.py)

## 3. 会话、流式消息与操作代理

每次会话访问和流式执行先用当前 Bearer 调 Java `/api/auth/me` 取得可信用户 ID。BFF 按 `conversationId + userId` 检查归属后才允许读取检查点。查询他人或不存在的会话统一返回 `404`，同一会话已有消息在执行时返回 `409`。客户端提交的消息使用 JSON。

| FastAPI 路由 | 请求与成功响应 |
| --- | --- |
| `POST /api/v1/conversations` | 无请求体。创建本人会话，`201` 返回 `Conversation`。 |
| `GET /api/v1/conversations` | `200` 返回 `{items: Conversation[]}`，按最近更新倒序。 |
| `GET /api/v1/conversations/{conversationId}` | `200` 返回 `Conversation` 的字段和 `messages: Message[]`，消息按时间正序。 |
| `POST /api/v1/conversations/{conversationId}/messages/stream` | `{content: string}`，去除首尾空白后须非空。校验通过后返回 `200 text/event-stream`。 |

`Conversation = {conversationId: string, createdAt: string, updatedAt: string}`。`Message = {messageId: string, role: "user" | "assistant", content: string, createdAt: string}`。日期时间用带时区的 ISO 8601 字符串。BFF 面向浏览器的资源 ID 使用字符串，避免 Java `Long` 在 JavaScript 中丢失精度。

### SSE 事件

使用 `event: <事件名>`、`data: <JSON 对象>` 和空行分隔帧。表中字段均必填，`null` 明示可空。流以一帧 `meta` 开场，以一帧 `done` 或 `error` 结束。中间五类事件可省略或重复，`text_delta.delta` 按到达顺序拼接，卡片和引用按其 ID 更新。开流前的认证、归属和输入错误用 HTTP 状态返回，开流后的执行错误用 `error` 帧。

| 类别 | 事件名 | `data` JSON 字段 |
| --- | --- | --- |
| 元数据 | `meta` | `{conversationId: string, runId: string, messageId: string}`，`messageId` 是本轮助手消息 ID。 |
| 进度 | `status` | `{stage: "working" \| "reading" \| "preparing", message: string}`，只传可展示的进度。 |
| 场次卡片 | `activity_cards` | `{items: [{activityId: string, sessionId: string, title: string, startsAt: string, endsAt: string, remainingCapacity: integer \| null}]}`，余量是查询时的快照。 |
| 规则引用 | `citations` | `{items: [{citationId: string, title: string, source: string, excerpt: string}]}`，`source` 为文档定位或稳定链接。 |
| 确认卡片 | `confirmation_card` | `{actionId: string, actionType: ActionType, sessionId: string, activityTitle: string, startsAt: string, endsAt: string, expiresAt: string, summary: string}`，卡片内容来自 Java 准备结果。 |
| 文本增量 | `text_delta` | `{delta: string}`。 |
| 终止 | `done` / `error` | `done` 为 `{messageId: string, finishReason: "completed" \| "awaiting_confirmation"}`，表示本轮输出已保存。 `error` 为 `{code: string, message: string, retryable: boolean}`，只包含可公开的错误信息。 |

### 确定性操作代理

| FastAPI 路由 | 对应 Java 路由 |
| --- | --- |
| `POST /api/v1/actions/{actionId}/confirm` | `POST /api/agent-actions/{actionId}/confirm` |
| `POST /api/v1/actions/{actionId}/reject` | `POST /api/agent-actions/{actionId}/reject` |
| `GET /api/v1/actions/{actionId}` | `GET /api/agent-actions/{actionId}` |

浏览器只通过路径提交 `actionId`。这些路由不接收请求体或业务查询参数，活动场次 `sessionId`、`actionType`、操作者和目标从 Java 账本及当前认证上下文取得。FastAPI 用该用户的 Bearer 转发，Java 检查操作归属。模型和 Agent 工具只可读取和准备操作。确认、拒绝、直接业务写入接口及任意 URL 请求均排除在工具能力之外。模型看到的文字“确认”不触发写入。

确认请求超时或断线时，前端继续查询同一 `actionId`，以 Java 返回的账本状态和结果为准。客户端可用同一 ID 重发确认，普通业务写入按账本去重。换场次、换操作类型或改投候补时，必须重新准备并展示确认卡片。

## 4. Java 操作账本（Day 4–6）

`com.localhub.agentaction` 承担操作准备、归属、生命周期和结果落账。预约、候补及其取消继续复用现有 Service。确认卡片只描述准备时的目标和有效期。执行时用现有 Service 重新检查资格、截止时间、队列和余量。

| `agent_action` 字段 | 约定 |
| --- | --- |
| `id` | Java 生成的操作主键，API 中为字符串 `actionId`。 |
| `user_id` | 来自 JWT 主体，每次读写按此限定归属。 |
| `prepare_request_id` | Python 在首次准备副作用前生成并保存的稳定请求 ID，图节点重放复用。唯一索引为 `uk_agent_action_prepare(user_id, prepare_request_id)`。 |
| `action_type`、`session_id`、`target_id` | 准备后固定。P0 类型为 `RESERVE`、`JOIN_WAITLIST`，`target_id` 为空。P1 类型为 `CANCEL_RESERVATION`、`CANCEL_WAITLIST`，`target_id` 对应本人订单或候补记录。 |
| `status`、`expires_at` | 初始 `PENDING`。普通终态为 `SUCCEEDED`、`FAILED`、`REJECTED`、`EXPIRED`。P1 热点可报告 `EXECUTING` 或 `UNKNOWN` 并继续查证。 |
| `result_json`、`error_code`、`error_message` | 保存可展示的结构化结果（含关联订单或候补 ID）或业务失败原因。 |
| `created_at`、`updated_at`、`confirmed_at` | 记录创建、变更和开始执行的时间。尚未确认时 `confirmed_at` 为空。 |
| `hot_request_id` | P1 热点提交前持久化的稳定申请号，提交、查询和恢复复用。 |

四个接口沿用 Java `ApiResponse` 封装。对外操作快照至少有 `{actionId, actionType, sessionId, targetId, status, expiresAt, result, error}`，`result` 和 `error` 无值时为 `null`，`error` 有值时为 `{code, message}`。准备响应同时从 Java 返回确认卡片需要的标题、场次时间和摘要。动作未找到和非本人统一为 `404`。

| Java 路由 | 契约 |
| --- | --- |
| `POST /api/agent-actions` | 入参 `{prepareRequestId, actionType, sessionId, targetId?}`，业务 ID 沿用 Java 的 `Long`。成功返回操作快照。同用户同请求 ID 与同参数返回原操作，参数不符返回 `409`。准备不改变名额、订单或候补状态。取消类操作须验证目标属于当前用户且与场次一致。 |
| `POST /api/agent-actions/{actionId}/confirm` | 无业务请求体，接入 `transactionalWrites`。同一操作的重复确认返回原执行结果，拒绝或失效的操作返回 `409`。普通确定性业务失败以 `FAILED` 快照返回，热点未决结果以 `202` 及当前快照返回。 |
| `POST /api/agent-actions/{actionId}/reject` | 无业务请求体。与确认争用同一操作行锁，将本人有效的 `PENDING` 改为 `REJECTED`。重复拒绝返回同一快照，已执行、执行中或失效的操作返回 `409`。 |
| `GET /api/agent-actions/{actionId}` | 返回本人操作和已知结果。查询不执行预约或候补，热点结果按原申请号查询。 |

### 普通确认的两个事务阶段

1. **执行并落账。** 以 `TransactionTemplate` 显式设置 `READ_COMMITTED`，锁定本人操作行并重读状态和有效期。待确认操作调用 Spring 代理上的现有普通业务 Service，业务变更与 `SUCCEEDED` 快照同事务提交。`transactionalWrites` 将账号版本检查交给业务事务，重复确认、已拒绝、过期、未找到等提前返回分支都必须在活动事务内先调用 `AccountWriteGuard.requireCurrent(userId, authVersion)`。执行分支沿用现有 Service 的锁内复核。没有通过复核时不返回账本结果。
2. **执行事务回滚后落失败。** 确定性业务异常让执行事务先完整回滚，再用另一笔 `TransactionTemplate(READ_COMMITTED)` 事务锁定同一操作，复核账号版本，仅在仍为 `PENDING` 时保存 `FAILED`。等待期间若其他请求已落下终态，则使用该终态。数据库或网络故障导致结果未决时，以原操作 ID 查证，不写成确定性失败。两个阶段间没有外层事务，避免持有旧锁或加入已标记回滚的事务。

实际锁顺序以当前 Core 为准。普通预约、申请候补在 Agent 操作行排他锁之后，依次取得活动共享锁、场次排他锁和账号共享锁，再进行订单或候补写入。取消路径在场次锁之后先锁定并重读本人订单或候补，再取账号共享锁。已有业务入口无需锁操作行。需要场馆锁的管理操作仍遵循场馆 → 活动 → 场次。执行分支不要为了统一复核而提前获取账号锁，避免与现有业务顺序相反。[@Transactional 与活动锁协议](12-locking-and-transactions.md) · [普通预约 Service](../src/main/java/com/localhub/reservation/service/impl/ReservationServiceImpl.java) · [候补 Service](../src/main/java/com/localhub/waitlist/service/impl/WaitlistServiceImpl.java) · [账号版本复核](../src/main/java/com/localhub/auth/service/AccountWriteGuard.java)

`isHotSession` 读取持久化的热点模式。锁外结果只用于定位，最终普通路径须在活动和场次锁内读新值。Day 4 给这一查询配置 MyBatis `flushCache=TRUE, useCache=false` 或等价的语句级边界，确保同一 SqlSession 的锁前结果不会被锁后检查复用。`useCache=false` 单独使用只关闭二级缓存。普通路径沿用 `requireSynchronousSession`，热点切换时不得回退到普通写入。P1 热点提交在事务外复用已有命令路径和已落账的 `hot_request_id`，受理或未知都要沿原申请号查结果。[场次 Mapper](../src/main/java/com/localhub/activitysession/mapper/ActivitySessionMapper.java) · [Java 认证路由配置](../src/main/java/com/localhub/auth/config/SecurityConfiguration.java)

## 5. 测试隔离与自检

- Python 单测中，HTTP 调用使用 `httpx.MockTransport`，SQLite 使用 pytest 的 `tmp_path` 路径。默认 `pytest` 不依赖真实百炼、Qdrant 或 MySQL，也不读取工作区的私有 `.env`。
- Java 的 `agent_action` 集成测试使用独立测试库或隔离夹具，不在默认 `localhub` 演示数据上执行写入。二审关注并发确认、回滚后落失败、终态重放时的账号版本复核、锁后热点模式重读。
- `GET /health` 只返回进程状态和脱敏配置。`GET /health/dependencies` 并发访问 Java `/actuator/health` 和 Qdrant `/readyz`。单项返回 `status`（`ok`、`unreachable`、`timeout`、`http_error`）、`status_code`（没收到 HTTP 状态时为 `null`）和毫秒耗时 `elapsed_ms`。任一依赖异常时，整体返回 `503` 与 `status: "degraded"`。两个端点均不调用模型。
- 真服务冒烟通过 `uv run --locked python scripts/smoke_check.py <选项>` 在 `agent-service/` 手动执行。`--check-qdrant` 写入并清理随机命名的临时集合，`--check-localhub` 检查健康和分类，`--check-llm` 通过百炼 OpenAI 兼容接口发出一次短对话和一次向量请求，可能计费。`--check-all` 包含这两次模型请求。[百炼对话 API](https://www.alibabacloud.com/help/en/model-studio/qwen-api-via-openai-chat-completions) · [百炼 Embedding API](https://www.alibabacloud.com/help/en/model-studio/embedding-interfaces-compatible-with-openai)
