# 普通同步预约 vs 热点异步预约同口径 HTTP 压测套件

本目录公开简历与主仓库 README 中引用的 **50 / 100 / 200 并发 HTTP 同口径对照压测** 的独立客户端源码、自动化编排脚本及 27 个独立场次的原始实验 CSV 数据。

## 1. 目录文件说明

| 文件 | 用途 |
| --- | --- |
| `Load.java` | 独立 Java 21 `HttpClient`（HTTP/1.1 Keep-Alive）并发发压与 JMX 采样客户端，直接复用后端 `JwtTokenIssuer` 统一签发压测用户与 `ADMIN` 管理端 JWT、分批预热连接并记录每笔请求的纳秒级起止时间与响应载荷 |
| `run_benchmark.py` | 端到端隔离环境编排器：克隆隔离 MySQL 库、拉起 3 节点 Redis Cluster（`7401–7403`，`appendfsync always`）与 3 节点 RabbitMQ Stream（`15552–15554`，3 副本）、启动独立 Spring Boot 实例（`18080`），在发压期间**并行独立采样** HTTP 完成、MySQL 落库完成、Redis 回写结算与 InnoDB 行锁等待，输出单轮明细与 `median/min/max` 汇总 CSV，并在退出时自动销毁全部临时资源 |
| `results/rounds.csv` | 全部 27 个场次（6 组预热 `*W` + 18 组正式轮次 `A50/B50/A100/B100/A200/B200` + 3 组同账号 50 并发正确性实验 `C1-A/C1-B/C2-B`）的单轮原始统计 |
| `results/summary.csv` | 6 组并发梯度在 3 轮正式测试上的 `median / min / max` 聚合汇总 |

## 2. 从零干净环境复现步骤

无需依赖任何私有存量库，在一台干净机器上按以下 4 步即可完整复现：

```powershell
# 1. 初始化独立的基线种子库 localhub_seed（默认不触碰开发库 localhub；若数据库非空默认拒绝覆盖，重置需显式加 --reset）
python scripts/seed-baseline-data.py

# 2. 打包可执行 Spring Boot Jar（跳过单测以加速构建）
mvn package -DskipTests

# 3. （可选）45 秒快速冒烟：验证 ADMIN JWT 鉴权、热点场次 READY、同步/异步满额与同账号并发响应分类对账及资源清理（支持 uv 自动加载 PEP 723 依赖）
uv run --no-project benchmarks/http-hot-reservation/run_benchmark.py --source-schema localhub_seed --smoke-only

# 4. 一键运行完整 27 场次（50/100/200 并发交叉压测 + 同账号并发对账），输出 reproduced_rounds.csv 与 reproduced_summary.csv
uv run --no-project benchmarks/http-hot-reservation/run_benchmark.py --source-schema localhub_seed
```

> 默认读取根目录 `application-secret.yml` 或环境变量 `LOCALHUB_DB_USERNAME` / `LOCALHUB_DB_PASSWORD` 连接本地 MySQL（`127.0.0.1:3306`）。压测从 `localhub_seed` 克隆独立临时库 `localhub_bench_<12位hex>`，不修改源库，结束后自动 `DROP DATABASE` 并停止 `7401–7403` / `localhub-hot-it` 容器。

## 3. 实验规格与核心指标字段对照

- **服务侧固定参数**：Tomcat `max-threads=200`、HikariCP `maximum-pool-size=10`（`connection-timeout=3000ms`）、热点维护间隔 `150 ms`，关闭无关定时任务。
- **持久化参数**：MySQL `innodb_flush_log_at_trx_commit=1` & `sync_binlog=1`；Redis Cluster `appendonly yes` & `appendfsync always`；RabbitMQ Stream `replicas=3`。
- **负载设计**：每轮新建独立场次（容量 `400`），由 `2,000` 名不同 `ENABLED` 用户各发 1 次请求；每档并发（`50 / 100 / 200`）采用 `AB / BA` 交替顺序执行 1 轮预热 + 3 轮正式测试，取 3 轮中位数：
  - **A 组（同步直写）**：`POST /api/reservations`（返回 `200 CONFIRMED` 或 `409 场次名额不足`）
  - **B 组（热点异步）**：`POST /api/hot-sessions/{sessionId}/commands`（返回 `202 ACCEPTED` 或 `409 FULL`）
- **CSV 核心列含义**：
  - `http` / `rps`：本轮 2,000 次 HTTP 请求窗口总耗时（ms）与入口吞吐量（req/s）
  - `p50` / `p95` / `p99`：全量请求端到端 HTTP 响应延迟分位数（ms）
  - `yes95` / `full95`：获准（400 笔）与满额拒绝（1,600 笔）子集的响应 P95（ms）
  - `db` / `sync`：400 笔有效订单全部写入 MySQL 的完成耗时（ms）与全部结果回写至 Redis 的完成耗时（ms）
  - `waits` / `waitMs` / `activity_session`：期间 `Innodb_row_lock_waits` 增量、累计锁等待（ms）及 `performance_schema` 采样的 `activity_session` 表行锁等待峰值
  - `ACCEPTED` / `CONFIRMED` / `SUCCEEDED` / `FULL` / `DUPLICATE` / `USER_PENDING` / `OTHER409`：各 HTTP 响应状态与拒绝原因计数（`pass=1` 要求 `OTHER409=0` 且各场景响应数与订单、命令结果、Outbox 严格对账）
  - `orders` / `remaining` / `outbox` / `commands` / `success` / `failed` / `over` / `duplicates`：最终落库有效订单数、剩余名额、Outbox 确认通知事件数、热点命令结果总数/成功数/失败数、超卖数、重复有效订单数
