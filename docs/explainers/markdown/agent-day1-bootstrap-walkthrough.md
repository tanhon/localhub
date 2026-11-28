# Day 1 代码与流程详解：服务契约、配置加载、健康探测与冒烟脚本

> 对应阶段：Day 1 / M0（契约冻结与工程初始化）  
> 涉及文件：  
> - 契约基线：[docs/agent-service-contract.md](../../agent-service-contract.md)  
> - 依赖锁定：[agent-service/pyproject.toml](../../../agent-service/pyproject.toml)  
> - 配置模型：[agent-service/app/config.py](../../../agent-service/app/config.py)  
> - 服务入口：[agent-service/app/main.py](../../../agent-service/app/main.py) 与 [agent-service/main.py](../../../agent-service/main.py)  
> - 冒烟脚本：[agent-service/scripts/smoke_check.py](../../../agent-service/scripts/smoke_check.py)  
> - 单元测试：[agent-service/tests/test_config_and_health.py](../../../agent-service/tests/test_config_and_health.py)

---

## 1. Day 1 到底做了什么，为什么要先做这些？

Day 1 没写一条业务对话或预约代码，而是完成了三件“打地基”的事：

1. **冻结跨服务契约（[agent-service-contract.md](../../agent-service-contract.md)）**：把后续 14 天 Python BFF、前端 SSE、Java `agent_action` 账本之间的 URL、字段、认证方式（方案 A 同源 Cookie + CSRF）、事务与锁顺序写成唯一标准。以后 Codex 写代码、我做二审、你做验收，全按这份文档核对。
2. **搭建 `agent-service` 工程骨架**：把原来只有 45 行练习代码的目录，升级成带依赖锁（`uv.lock`）、安全配置校验（`pydantic-settings`）、连接池生命周期（FastAPI `lifespan`）和健康检查的标准 Python 服务。
3. **打通真实基础设施连通性**：确认本机 Qdrant 容器（`127.0.0.1:6333`）可读写并自动清理测试集合，确认百炼 `qwen-plus` 与 `text-embedding-v4`（1024 维）可正常返回且不打印密钥。

---

## 2. 一笔具体请求贯穿全流程：`GET /health/dependencies`

假设此时你已经在 `agent-service/` 目录运行：

```powershell
uv run --locked uvicorn app.main:app --host 127.0.0.1 --port 8000
```

初始状态（与本机实测一致）：
- 本机 Qdrant 容器已运行在 `127.0.0.1:6333`；
- Java LocalHub 尚未启动，`127.0.0.1:8080` 关闭；
- `agent-service/.env` 里已填 `DASHSCOPE_BASE_URL` 和 `DASHSCOPE_API_KEY`。

现在浏览器或终端发出请求：`GET http://127.0.0.1:8000/health/dependencies`。下面一步步看代码怎样运转。

### 第一步：启动阶段 `create_app()` 与 `lifespan` 初始化

在 [agent-service/app/main.py](../../../agent-service/app/main.py#L39-L58)：

1. Uvicorn 导入 `app.main:app` 时，执行 `app = create_app()`（第 86 行）。
   - **为什么做成工厂函数 `create_app(settings=None, *, transport=None)`？**  
     如果把 `Settings()` 和 `httpx.AsyncClient` 直接写在文件顶层，写单元测试时就很难替换成假配置或 `MockTransport`。做成工厂函数后，生产环境传空参数读真实配置，测试环境直接塞进隔离配置和模拟网络传输。
2. 进程真正启动时，FastAPI 调用 `lifespan(app)`（第 45–56 行）：
   - `config = settings if settings is not None else Settings()`：此时才读取 `.env` 与环境变量。如果配置格式非法，服务会在启动瞬间报错退出，不会带病上线。
   - `async with httpx.AsyncClient(base_url=str(config.localhub_base_url), timeout=config.request_timeout_seconds, trust_env=False, transport=transport) as client:`：
     - **连接池复用**：整个 Python 进程共用这一个异步 HTTP 客户端，挂在 `app.state.http_client`，不用每次请求都重新建立 TCP 连接。
     - **`trust_env=False`（关键避坑）**：Windows 本机经常开了系统代理（HTTP_PROXY）。如果不关掉 `trust_env`，请求 `http://127.0.0.1:8080` 或 `6333` 会被代理软件截走并报莫名其妙的 502。关掉后回环地址直连本机。
     - **`yield` 之后**：等你按 `Ctrl+C` 关停服务时，退出 `async with` 块自动关闭连接池，不泄漏套接字。

### 第二步：配置怎么加载、密钥为什么不会泄漏（[app/config.py](../../../agent-service/app/config.py)）

`Settings()` 继承自 `pydantic_settings.BaseSettings`（第 10–17 行）：

- **优先级**：系统环境变量 > `agent-service/.env` > 代码里的默认值（已在 [test_environment_overrides_dotenv](../../../agent-service/tests/test_config_and_health.py#L40-L53) 用自动化测试验证）。
- **`SERVICE_DIR = Path(__file__).resolve().parents[1]`（第 7 行）**：
  - `__file__` 是 `.../agent-service/app/config.py`，`parents[1]` 永远固定指向 `agent-service/` 目录。
  - 所以无论你在项目根目录还是 `agent-service/` 目录启动，`agent_sqlite_path` 经 `resolve_sqlite_path`（第 43–47 行）拼接后始终指向 `agent-service/data/agent_service.sqlite3`，不会到处散落新的 SQLite 文件。
- **三重防密钥泄漏设计**：
  1. `dashscope_api_key: SecretStr | None = Field(default=None, repr=False, exclude=True)`（第 24 行）：`SecretStr` 阻止直接转明文字符串，`repr=False` 阻止调试打印对象时露出，`exclude=True` 阻止 `model_dump()` / JSON 序列化带出它。
  2. `hide_input_in_errors=True`（第 16 行）：就算配置校验失败抛异常，Pydantic 报错里也不会把原始环境变量值打印出来。
  3. 白名单方法 `safe_summary()`（第 49–58 行）：`/health` 只返回手写白名单字段，只告诉调用方 `"dashscope_api_key_configured": true/false`，就算以后新增敏感配置也不会意外出现在接口响应里。
- **URL 校验（第 31–41 行）**：`validate_base_url` 拒绝带用户名、密码、查询参数或 `#fragment` 的基地址，防止配置被拼坏或带入凭据。

### 第三步：并发探测与异常分支（[app/main.py](../../../agent-service/app/main.py#L19-L81)）

请求进入 `health_dependencies()`（第 66 行）：

1. **并发发出两个探测**（第 71–74 行）：
   ```python
   localhub, qdrant = await asyncio.gather(
       probe(client, "/actuator/health"),
       probe(client, f"{str(config.qdrant_url).rstrip('/')}/readyz"),
   )
   ```
   - `asyncio.gather(...)` 让两个网络请求同时发出，而不是先等 LocalHub 超时 15 秒再去查 Qdrant。
   - 注意一个精巧写法：`client` 的 `base_url` 是 `http://127.0.0.1:8080`，传相对路径 `"/actuator/health"` 会发往 Java；传完整绝对 URL `"http://127.0.0.1:6333/readyz"` 时，`httpx` 会忽略 `base_url` 直接请求 Qdrant。
2. **`probe()` 把四种网络结果规整为统一结构**（第 19–36 行）：

| 触发场景 | 捕获分支 | `status` | `status_code` | 含义 |
| --- | --- | --- | --- | --- |
| 对端返回 200 | `response.is_success` 为真 | `"ok"` | `200` | 依赖健康 |
| 对端返回 503/500 | `response.is_success` 为假 | `"http_error"` | `503` | 进程活着但服务异常 |
| 超过 `request_timeout_seconds` | `httpx.TimeoutException` | `"timeout"` | `null` | 对端卡住或网络超时 |
| 端口未监听 / 连接被拒 | `httpx.RequestError` | `"unreachable"` | `null` | 服务未启动或地址错 |

3. **汇总 HTTP 状态码**（第 75–81 行）：
   - 只有 `localhub["status"] == qdrant["status"] == "ok"` 才返回 HTTP `200` 和 `"status": "ok"`。
   - 在我们初始状态下，LocalHub 未启动（`unreachable`）、Qdrant 正常（`ok`），所以整体返回 **HTTP `503`** 与 `"status": "degraded"`，前端或脚本一眼就能看出是哪一个依赖没就绪。
   - **刻意不测 LLM**：健康检查可能被频繁轮询，绝不在这里调收费的百炼接口。

---

## 3. 真实依赖怎么手动验收：[scripts/smoke_check.py](../../../agent-service/scripts/smoke_check.py)

默认 `pytest` 必须离线、快速、零费用（用 `httpx.MockTransport` 模拟网络）。需要验证真实外部服务时，手动运行 `smoke_check.py`：

- `--check-qdrant`（第 20–58 行）：
  1. 用 `uuid4().hex` 生成随机临时集合名 `agent_smoke_<随机串>`，避免和后续正式集合 `localhub_rules` 冲突；
  2. 创建 2 维余弦相似度集合 → `upsert` 写入 1 个带 `{"smoke": True}` 的向量点 → `query_points` 查回并核对 ID 和 payload；
  3. **`finally:` 块（第 42–45 行）**：哪怕写入或查询中途抛异常，也会删除临时集合，不留垃圾数据。
- `--check-llm`（第 61–124 行）：
  1. 显式调用 `/chat/completions`（`max_tokens=32` 控成本）和 `/embeddings`（显式指定 `"dimensions": 1024` 并断言返回确实是 1024 维）；
  2. 出错时只打印 `HTTP 状态码` 或异常类名，不打印上游响应正文或请求头，防止把授权信息打进终端日志。
- `--check-localhub`（第 127–150 行）：检查 `/actuator/health` 和 `/api/categories`，若未启动则给出清晰提示并返回非零退出码 `1`。

---

## 4. 方案 A（同源 BFF 确认边界）核心脉络速览

[docs/agent-service-contract.md](../../agent-service-contract.md) 已把你选定的方案 A 冻结成开发规范，后续 Day 2–6 会按这张数据流落地：

```text
浏览器（只存 HttpOnly Cookie + 内存中的 CSRF Token，拿不到 JWT）
  │
  ├─ 1. 登录：POST /api/v1/auth/login ──▶ FastAPI 校验 Origin ──▶ Java /api/auth/login
  │                                        └─ 内存保存 session_id -> (JWT, csrf_token)
  │
  ├─ 2. 对话：POST /api/v1/conversations/{id}/messages/stream
  │       └─ FastAPI 校验 Cookie + Origin + X-CSRF-Token
  │       └─ 转发 JWT 调 Java /api/auth/me 拿可信 userId，查 SQLite 会话归属
  │       └─ LangGraph 只允许调用只读工具 & prepare_action（生成 Java PENDING 卡片）
  │       └─ SSE 推回 7 类结构化事件（meta / status / activity_cards / citations / confirmation_card / text_delta / done|error）
  │
  └─ 3. 点击确认：POST /api/v1/actions/{actionId}/confirm（确定性代理路由，不经过 LLM！）
          └─ 校验 Cookie + Origin + X-CSRF-Token，只接受路径中的 actionId
          └─ 转发当前用户 JWT ──▶ Java POST /api/agent-actions/{actionId}/confirm
          └─ Java 两阶段 TransactionTemplate 执行原预约/候补 Service 并落账
```

---

## 5. 二审复核记录（Antigravity）

- **改动边界**：`git diff --stat -- src/ pom.xml` 为空，Java 源码零修改；`.env` 与 `data/` 均被 `.gitignore` 忽略。
- **清理插曲**：Codex 执行期间其本机 Hook 在根目录留下了 9 个 0 字节文件（来自 Markdown 文本的 `>` 重定向符号），二审时已一并清理。
- **独立复验结果**：
  - `uv sync --locked`：69 个依赖包校验通过；
  - `uv run --locked pytest -v`：**11/11 通过（0.24s）**；
  - `smoke_check.py --check-qdrant`：**通过（442.0 ms，临时集合已删净）**；
  - `smoke_check.py --check-llm`：**通过**（`qwen-plus` 628.7 ms / 14 tokens；`text-embedding-v4` 137.1 ms / 1024 维 / 5 tokens）。
