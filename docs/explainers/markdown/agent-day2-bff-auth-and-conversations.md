# Day 2 代码与流程详解：同源 BFF 认证、CSRF/Origin 防护与 SQLite 会话归属

> 对应阶段：Day 2 / M1 第一部分  
> 契约基线：[docs/agent-service-contract.md](../../agent-service-contract.md)  
> 涉及文件：  
> - 客户端：[app/clients/localhub.py](../../../agent-service/app/clients/localhub.py)  
> - 会话存储：[app/auth/session_store.py](../../../agent-service/app/auth/session_store.py)  
> - 认证依赖：[app/auth/dependencies.py](../../../agent-service/app/auth/dependencies.py)  
> - 认证接口：[app/api/auth.py](../../../agent-service/app/api/auth.py)  
> - 会话接口：[app/api/conversations.py](../../../agent-service/app/api/conversations.py)  
> - SQLite 仓库：[app/storage/conversations.py](../../../agent-service/app/storage/conversations.py)  
> - 服务装配：[app/main.py](../../../agent-service/app/main.py)  
> - 自动化测试：[tests/test_auth_and_conversations.py](../../../agent-service/tests/test_auth_and_conversations.py)

---

## 1. 一句话先讲清 Day 2 解决了什么问题

Day 2 搭起了 Python `agent-service` 的**第一道安全门与会话底座**：
1. 浏览器通过 Python 同源登录，**JWT 只留在 Python 内存**，浏览器只拿 `HttpOnly Cookie` 和 `CSRF Token`；
2. 每次业务请求都由 Python 带着当前用户的 JWT 实时问 Java `/api/auth/me` 确认“账号还活着、令牌没被撤销、没改密码”；
3. 用户创建和读取的对话保存在本地 SQLite，按 Java 返回的真实 `userId` 做归属隔离，服务重启后重新登录就能找回自己的对话。

---

## 2. 职责地图与阅读顺序

不要按文件名零散看，按**请求流动的方向**读这 7 个文件：

```text
[1] app/main.py                  ← 启动时把连接池、SessionStore、LocalHubClient、SQLite 仓库装进 app.state
        │
        ▼
[2] app/api/auth.py              ← 接收浏览器登录 / 查当前用户 / 登出请求
[3] app/api/conversations.py     ← 接收浏览器创建 / 列表 / 查看会话详情请求
        │
        ▼（进入路由函数前，FastAPI 自动先跑 Depends 依赖链）
[4] app/auth/dependencies.py     ← 校验 Cookie、Origin、X-CSRF-Token，并实时调 Java 核验身份
        │                        │
        ▼                        ▼
[5] app/auth/session_store.py    [6] app/clients/localhub.py
    内存会话表 (session_id ->        发 HTTP 给 Java 8080，校验
     JWT + csrf_token + 过期时间)     ApiResponse.data 并映射错误码
        │
        ▼（鉴权通过后回到路由函数）
[7] app/storage/conversations.py ← 用可信 user_id 操作 SQLite（带锁 + 事务提交/回滚）
```

---

## 3. 四个最容易搞混的“凭据/编号”并排对照

在看代码前，先把 Day 2 里反复出现的 4 个字符串彻底分清（以下示例值均为假设）：

| 名称 | 在哪生成 | 谁保存 | 谁读取 | 何时改变 | 异常或不匹配会怎样 |
| --- | --- | --- | --- | --- | --- |
| `access_token`（JWT，如 `eyJhbG...`） | **Java** `/api/auth/login` 签发 | **只在 Python 内存 `SessionStore`**（`repr=False`），永不落盘、永不发给浏览器 JS | Python `LocalHubClient` 放进发往 Java 的 `Authorization: Bearer` 头 | 重新登录换新；登出/改密/过期后失效 | Java 返回 `401`，Python 删本地会话并清 Cookie |
| `session_id`（如 `r8K2...`） | **Python** `SessionStore.create` 用 `secrets.token_urlsafe(32)` 生成 | Python 内存字典的 Key + 浏览器 **`HttpOnly` Cookie**（`localhub_agent_session`） | 浏览器发请求自动带上，Python `require_session` 读取 | 每次重新登录轮换新值、淘汰旧值；登出或服务重启失效 | 缺失或查不到 → Python 直接返 `401`（不打扰 Java） |
| `csrf_token`（如 `p9Q1...`） | **Python** `SessionStore.create` 用 `secrets.token_urlsafe(32)` 生成 | Python 内存 `AuthSession` + 浏览器前端内存（通过 `/login` 或 `/me` 响应体拿到） | 前端每次**写请求**手动塞进请求头 `X-CSRF-Token`，Python `require_csrf` 比对 | 随每次重新登录和 `session_id` 一起换新 | 缺失或不匹配 → Python 直接返 `403`（不调 Java） |
| `conversation_id`（UUID，如 `c1a2-...`） | **Python** `ConversationStore.create_conversation` 用 `uuid4()` 生成 | **SQLite** `conversations` 表（绑定 `owner_user_id`） | 前端路径传参，Python 查 SQLite 时同时按 `conversation_id + owner_user_id` 过滤 | 一旦创建不变；重启后仍在 SQLite | 不存在或属于他人 → 统一返 `404`（防遍历他人 ID） |

---

## 4. 一笔具体场景贯穿全流程（假设数据）

**角色与初始状态（均为假设值）**：
- 用户 A（`userId = 1001`，邮箱 `alice@example.com`），用户 B（`userId = 2002`）；
- Java LocalHub 运行在 `http://127.0.0.1:8080`，Python `agent-service` 运行在 `http://127.0.0.1:8000`；
- `ALLOWED_ORIGINS = ["http://127.0.0.1:8000"]`，SQLite 初始为空表。

**目标**：用户 A 登录 → 创建一条新会话 → 查列表和详情 → 用户 B 尝试偷看该会话被拒。

### 阶段 1：启动装配（[app/main.py](../../../agent-service/app/main.py#L50-L72)）

```python
async with httpx.AsyncClient(...) as client, aiosqlite.connect(config.agent_sqlite_path) as database:
    store = ConversationStore(database)
    await store.initialize()
    app.state.settings = config
    app.state.http_client = client
    app.state.session_store = SessionStore()
    app.state.localhub_client = LocalHubClient(client)
    app.state.conversation_store = store
    yield
```

- **语法点**：`async with A as x, B as y:` 一次进入两个异步上下文管理器（相当于 Java `try (var a = ...; var b = ...) {}`），服务关闭时自动同时释放 HTTP 连接池和 SQLite 数据库连接。
- `await store.initialize()` 执行建表脚本并开启三个 SQLite 关键参数：
  - `PRAGMA busy_timeout=5000`：遇锁等待最多 5 秒，不瞬间报错；
  - `PRAGMA journal_mode=WAL`：开启预写日志，读写并发更稳；
  - `PRAGMA foreign_keys=ON`：SQLite 默认**关闭**外键约束，必须显式开启才会校验 `conversation_messages.conversation_id` 引用。
- `app.include_router(auth.router)` 和 `app.include_router(conversations.router)` 把拆在不同文件里的路由挂到主应用（类似 Spring 扫描不同 `@RestController`）。

### 阶段 2：用户 A 登录（`POST /api/v1/auth/login`）

浏览器发出：
- Header：`Origin: http://127.0.0.1:8000`、`Content-Type: application/json`
- Body：`{"email": "alice@example.com", "password": "secret"}`

**调用链**：

1. **前置依赖 `require_allowed_origin`**（[app/api/auth.py:48](../../../agent-service/app/api/auth.py#L48) → [app/auth/dependencies.py:65-70](../../../agent-service/app/auth/dependencies.py#L65-L70)）：
   - 取出请求头 `Origin`，去掉可能的尾斜杠，必须非空、不是 `"null"`、且精确在 `allowed_origins` 集合里；否则直接抛 `403`，**根本不调 Java**。
2. **手动校验 JSON 请求体**（[app/api/auth.py:57-64](../../../agent-service/app/api/auth.py#L57-L64)）：
   - 先核对 `Content-Type` 必须是 `application/json`（避免表单 CSRF 提交）；
   - 再手动调用 `LoginRequest.model_validate_json(await request.body())`。
   - **为什么不直接写 `def login(body: LoginRequest)` 让 FastAPI 自动校验？**  
     FastAPI 默认校验失败返回 422 时，会把出错的原始请求体放进 `"input"` 字段回显出来——可能把用户密码回显到响应或日志里！手动捕获 `ValidationError` 后统一返回固定文案 `422`，彻底杜绝密码泄漏。
3. **调 Java 登录接口**（[app/api/auth.py:68](../../../agent-service/app/api/auth.py#L68) → [app/clients/localhub.py:58-93](../../../agent-service/app/clients/localhub.py#L58-L93)）：
   - `LocalHubClient._request` 发送 `POST /api/auth/login`，显式设置 `follow_redirects=False`（防止异常重定向把 Authorization 头带去别的域名）。
   - 用 `JavaResponse[JavaLoginData].model_validate_json(response.content).data` 严格校验 Java 返回结构。
   - **Python 3.12 新语法**：`class JavaResponse[T](BaseModel):` 和 `def _read_data[T](...) -> T:` 是 Python 3.12 引入的泛型写法，和 Java 的 `class ApiResponse<T>` 几乎一模一样。
   - `Field(alias="accessToken")` 负责把 Java 的驼峰字段 `accessToken` 映射到 Python 的蛇形字段 `access_token`（类似 Jackson 的 `@JsonProperty("accessToken")`）。
4. **轮换创建内存会话 & 下发 Cookie**（[app/api/auth.py:69-78](../../../agent-service/app/api/auth.py#L69-L78) → [app/auth/session_store.py:20-33](../../../agent-service/app/auth/session_store.py#L20-L33)）：
   - `store.create(user.access_token, user.expires_at, old_cookie)`：生成全新 `session_id` 和 `csrf_token`，如果浏览器之前有旧 Cookie，先删旧会话再存新会话（防止会话固定攻击）。
   - `set_session_cookie` 写入 `HttpOnly; SameSite=Strict; Path=/`，如果是 HTTPS 再自动加 `Secure`，并附 `Cache-Control: no-store` 禁止缓存。
   - 返回 `{userId: "1001", displayName: "张三", expiresAt: "...", csrfToken: "p9Q1..."}`——注意 `userId` 转成了字符串，防止 Java 64 位 `Long` 超过 JS `Number.MAX_SAFE_INTEGER` 丢精度，且**绝不返回 `accessToken`**。

### 阶段 3：用户 A 创建对话（`POST /api/v1/conversations`）

浏览器发出：
- Cookie：`localhub_agent_session=r8K2...`
- Header：`Origin: http://127.0.0.1:8000`、`X-CSRF-Token: p9Q1...`

**FastAPI `Depends` 依赖链自动按顺序执行**（[app/api/conversations.py:25-30](../../../agent-service/app/api/conversations.py#L25-L30) → [app/auth/dependencies.py:73-135](../../../agent-service/app/auth/dependencies.py#L73-L135)）：

```text
require_authenticated_write
  └─ Depends(require_csrf)
       ├─ Depends(require_session)        ① 读 Cookie 查 SessionStore（缺失/过期 → 401）
       ├─ Depends(require_allowed_origin) ② 精确核对 Origin（不对 → 403）
       └─ compare_digest(X-CSRF-Token)    ③ 恒定时间比对 CSRF Token（不对 → 403）
  └─ _authenticate()                      ④ 拿内存里的 JWT 调 Java GET /api/auth/me（实时验签/撤销/账号版本）
```

- **为什么要 `secrets.compare_digest(a.encode(), b.encode())` 而不用 `==`？**  
  普通 `==` 遇到第一个不同字符就立刻返回，理论上可能被通过耗时差异猜测令牌（时序攻击）；`compare_digest` 固定花相同时间比完所有字节，而且转成字节 `.encode()` 后即使请求头里混进中文/非 ASCII 字符也能安全返回 `False` 而不是抛 `TypeError`。
- **进入路由函数 `create_conversation`**（[app/api/conversations.py:30](../../../agent-service/app/api/conversations.py#L30) → [app/storage/conversations.py:94-108](../../../agent-service/app/storage/conversations.py#L94-L108)）：
  - `owner_user_id` 直接取自第 ④ 步 Java 认证返回的 `user.user_id`（`"1001"`），前端根本没机会伪造用户 ID。
  - 进入 `async with self._write_transaction():`（[app/storage/conversations.py:82-92](../../../agent-service/app/storage/conversations.py#L82-L92)）：
    - 先抢 `self._lock`（`asyncio.Lock`），保证共享的单个 SQLite 连接上同一时刻只有一条事务在跑；
    - 正常跑完 `INSERT` 后 `await self._db.commit()`；
    - 如果中途报错——甚至客户端断网触发了 `asyncio.CancelledError`（它是 `BaseException` 不是 `Exception`）——`except BaseException:` 会先把未提交 SQL `rollback()` 再释放锁，防止把脏事务留给下一个请求！
  - 返回 `201` 和 `{conversationId, createdAt, updatedAt}`。

### 阶段 4：跨用户访问隔离（用户 B 尝试访问 A 的会话）

用户 B 登录拿到自己的 Cookie，请求 `GET /api/v1/conversations/<A的conversationId>`：
1. `require_authenticated_user` 走读请求依赖链（只需 Cookie + 实时 `/api/auth/me`，不要求 `X-CSRF-Token`），拿到 `user.user_id = "2002"`；
2. `get_conversation_detail(conversation_id, "2002")` 执行：
   ```sql
   SELECT conversation_id, created_at, updated_at FROM conversations
   WHERE conversation_id = ? AND owner_user_id = ?
   ```
3. 查不到记录 → 返回 `None` → 路由抛出 **`404 "会话不存在"`**（[app/api/conversations.py:48-49](../../../agent-service/app/api/conversations.py#L48-L49)）。
   - **为什么不是 `403`？** 返回 `403` 等于告诉黑客“这个会话 ID 确实存在，只是不属于你”；统一返回 `404` 可以彻底防止 ID 探测。

---

## 5. 正常路径 vs 失败与恢复路径对照表

| 场景 | 在哪一步拦截 | HTTP 状态码 | 本地内存会话变化 | 浏览器 Cookie 变化 | 后续怎么恢复 |
| --- | --- | --- | --- | --- | --- |
| 正常登录 | 通过 `Origin` + Java 登录 | `200` | 生成新 `session_id`，删旧会话 | 写入新 `HttpOnly` Cookie | 携带 Cookie 和 `csrfToken` 正常工作 |
| 伪造 `Origin` 登录 | `require_allowed_origin`（调 Java 前） | `403` | 不变 | 不变 | 仅允许同源 `127.0.0.1:8000` |
| 写请求缺/错 `X-CSRF-Token` | `require_csrf`（调 Java 前） | `403` | 不变 | 不变 | 页面调 `GET /api/v1/auth/me` 取当前 `csrfToken` |
| 令牌已被 Java 撤销或用户改密 | `_authenticate` 收到 Java `401` | `401` | **立即删除**本地会话 | 通过 `HTTPException.headers` **清除 Cookie** | 重新登录 |
| Java 或 Redis 短暂挂了（查 `/me` 或 `/logout`） | `LocalHubClient` 收到 `503` / 超时 `504` / 断连 `502` | `503`/`504`/`502` | **保留本地会话不删** | **保留 Cookie 不删** | Java 恢复后直接重试（尤其登出可重新完成 Redis 撤销） |
| 正常登出 | `logout` 等 Java `/api/auth/logout` 返回 `200` 后 | `204` | 删除本地会话 | 清除 Cookie | 需重新登录 |
| Python BFF 重启 | 内存 `SessionStore` 清空；SQLite 文件仍在磁盘 | 旧 Cookie 返 `401` | 新进程为空 | 清理旧 Cookie | 用同一账号重新登录，立刻读回原有会话与消息 |
| `append_message` 插入失败 | `_write_transaction` 捕获异常 | 抛异常 | 无关 | 无关 | `UPDATE updated_at` 与 `INSERT message` 一起回滚 |

---

## 6. 本轮新出现的 5 个 Python 语法速查（对照 Java）

1. **`@dataclass(frozen=True)`**（[session_store.py:9](../../../agent-service/app/auth/session_store.py#L9)）：  
   等价于 Java 的 `record`！自动生成构造方法、判等方法，`frozen=True` 表示字段只读不可修改；`field(repr=False)` 表示 `toString()` 时隐藏该敏感字段。
2. **`Annotated[AuthenticatedContext, Depends(require_authenticated_user)]`**（[api/auth.py:83](../../../agent-service/app/api/auth.py#L83)）：  
   Python 的类型包装语法：`Annotated[真实类型, 给框架看的元数据]`。意思是“参数 `user` 的类型是 `AuthenticatedContext`，值请 FastAPI 在进函数前先执行 `require_authenticated_user` 帮我算好注入进来”。
3. **`class JavaResponse[T](BaseModel):`**（[clients/localhub.py:30](../../../agent-service/app/clients/localhub.py#L30)）：  
   Python 3.12 泛型语法，等价于 Java 的 `class JavaResponse<T>`。
4. **`raise HTTPException(...) from None`**（[clients/localhub.py:51](../../../agent-service/app/clients/localhub.py#L51)）：  
   在 `except` 里重新抛出新异常时，加上 `from None` 切断原始底层异常链，避免把上游原始报错细节带出接口边界。
5. **`return ConversationDetail(**_summary(conversation), messages=messages)`**（[storage/conversations.py:155](../../../agent-service/app/storage/conversations.py#L155)）：  
   字典解包操作符 `**`：把 `_summary(conversation)` 返回的 `{"conversationId": ..., "createdAt": ..., "updatedAt": ...}` 拆成关键字参数传进去，再拼上 `messages=messages` 组成详情字典。
