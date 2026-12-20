# 普通同步预约 vs 热点异步预约同口径 HTTP 压测套件

本目录公开简历与主仓库 README 中引用的 **50 / 100 / 200 并发 HTTP 同口径对照压测** 的独立客户端源码、自动化编排脚本及 27 个独立场次的原始实验 CSV 数据。

## 1. 目录文件说明

| 文件 | 用途 |
| --- | --- |
| `Load.java` | 独立 Java 21 `HttpClient`（HTTP/1.1 Keep-Alive）并发发压与 JMX 采样客户端，按轮预签发真实 HS256 JWT、分批预热连接并记录每笔请求的纳秒级起止时间与响应载荷 |
| `run_benchmark.py` | 端到端隔离环境编排器：克隆隔离 MySQL 库、拉起 3 节点 Redis Cluster（`7401–7403`，`appendfsync always`）与 3 节点 RabbitMQ Stream（`15552–15554`，3 副本）、启动独立 Spring Boot 实例（`18080`）、交叉执行 27 轮实验、完成数据库与 Redis 对账并在退出时自动销毁全部临时资源 |
| `results/rounds.csv` | 全部 27 个场次（6 组预热 `*W` + 18 组正式轮次 `A50/B50/A100/B100/A200/B200` + 3 组同账号 50 并发正确性实验 `C1-A/C1-B/C2-B`）的单轮原始统计 |
| `results/summary.csv` | 6 组并发梯度在 3 轮正式测试上的 `median / min / max` 聚合汇总 |

## 2. 从零干净环境复现步骤

无需依赖任何私有存量库，在一台干净机器上按以下 4 步即可完整复现：

```powershell
# 1. 在空 MySQL 实例上建表并生成固定随机种子的基线测试数据（含 >=2,200 名可用测试用户与 5371/5375 基线场次）
python scripts/seed-baseline-data.py

# 2. 打包可执行 Spring Boot Jar（跳过单测以加速构建）
mvn package -DskipTests

# 3. 安装编排脚本所需的轻量 Python 驱动（如尚未安装）
pip install pymysql redis requests pyyaml psutil

# 4. 一键运行隔离环境 50/100/200 并发交叉压测与同账号并发对账（结束后自动清理临时库与容器）
python benchmarks/http-hot-reservation/run_benchmark.py
```

> 默认读取根目录 `application-secret.yml` 或环境变量 `LOCALHUB_DB_USERNAME` / `LOCALHUB_DB_PASSWORD` 连接本地 MySQL（`127.0.0.1:3306`），压测期间仅克隆临时数据库 `localhub_bench_<12位hex>`，不污染主库 `localhub`，结束后自动 `DROP DATABASE` 并停止 `7401–7403` / `localhub-hot-it` 容器。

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
  - `orders` / `remaining` / `over` / `duplicates`：最终落库有效订单数、剩余名额、超卖数、重复有效订单数
