# LocalHub 智能活动助手（Agent + RAG）

基于 FastAPI、LangGraph 与 Hybrid RAG 构建的对话式活动助手服务，对接 [LocalHub 预约主系统](../README.md) 业务接口与平台规则知识库，支持自然语言活动检索、带引用的规则问答、预约/候补/取消的待确认操作闭环及跨服务知识库热更新。

## 技术栈

| 分类 | 技术选型 |
| --- | --- |
| 服务与会话层 | Python 3.12+、FastAPI、同源 BFF 会话（`HttpOnly; SameSite=Strict` Cookie + CSRF 校验）、SSE 流式推送 |
| Agent 编排 | LangGraph `StateGraph`、`AsyncSqliteSaver`、SQLite（WAL 模式会话与执行追踪持久化） |
| 混合检索 (RAG) | Qdrant 向量数据库、纯 Python Lucene 平滑正值 IDF 本地 BM25、RRF 融合、百炼 `qwen3-rerank` |
| 模型接入 | 通义千问 `qwen-plus`（工具调用与生成）、`text-embedding-v4`（1024 维向量） |
| 测试与评测 | `uv`、`pytest`（424 项离线单元与故障注入测试）、112 题检索评测套件、28 题端到端业务沙盒评测 |

## 跨服务交互架构与安全边界

```mermaid
%%{init: {"flowchart": {"wrappingWidth": 360}}}%%
flowchart LR
    Browser["浏览器前端<br/>(SSE 流式)"] -- "HttpOnly Cookie<br/>+ X-CSRF-Token" --> BFF["FastAPI 同源 BFF"]
    BFF -- "内存会话持有 JWT" --> Graph["LangGraph<br/>四节点状态图"]
    BFF -- "确定性确认与拒绝<br/>(物理隔离于 LLM)" --> JavaConfirm["Java 确认/拒绝接口<br/>(/api/agent-actions/{id})"]
    Graph -- "只读查询工具<br/>+ prepare_action" --> JavaAPI["Java 核心业务 API<br/>(端口 8080)"]
    Graph -- "search_rules" --> Hybrid["Hybrid RAG 编排器<br/>(BM25 + Qdrant + RRF + 重排)"]
    JavaRule["Java 规则版本治理<br/>(ruledocument)"] -- "事务外向量同步<br/>/internal/v1/rules/*" --> Hybrid
```

### 1. 服务端会话隔离与 5 分钟待确认操作闭环

- **凭据不入图、不落盘**：浏览器仅通过同源 `HttpOnly` 会话 Cookie 与 FastAPI 通信；Java JWT 仅保存在服务端内存 `SessionStore` 与单轮 `AgentRuntimeContext` 中，不暴露给前端脚本，也不写入 LangGraph `AgentState`、SQLite Checkpoint 或日志。
- **写操作物理隔离与待确认账本**：大模型工具集中不挂载直接修改业务订单的接口，仅暴露 `prepare_action` 与 `get_action_status`：
  1. 发起取消预约或取消候补前，工具层强制校验当前轮次已查询过用户的可取消记录，拒绝盲猜单号；
  2. 调用 Java `POST /api/agent-actions/prepare` 创建有效期为 **5 分钟** 的 `PENDING` 待确认记录（按 `(user_id, prepare_request_id)` 唯一约束幂等），向前端下发 `event: confirmation_card`；
  3. 用户点击确认按钮时，直接请求确定性 FastAPI BFF 路由转发至 Java `confirm` 接口，在数据库事务内校验操作归属、`auth_version` 与有效期后执行；
  4. **兼容普通与热点场次**：普通场次在独立事务内同步建单并标记 `SUCCEEDED`；热点场次先通过短事务持久化 `hot_request_id + EXECUTING` 返回 `202`，事务外提交热点 Stream 并支持崩溃后按原申请号幂等续传与懒回写结算。

### 2. LangGraph 编排、跨端状态同步与回答约束

```mermaid
%%{init: {"flowchart": {"wrappingWidth": 360}}}%%
flowchart TD
    Start(["用户输入"]) --> Reconcile["回合前读时对账<br/>并发回查近期 PENDING 操作终态"]
    Reconcile --> Prepare["prepare_context<br/>组装系统提示词与瞬态近因锚点"]
    Prepare --> Model["call_model<br/>工具选择 / 参数纠偏 / 检索依据校验"]
    Model -- "存在工具调用<br/>或触发强制补查" --> Tools["run_tools<br/>只读查询 / 规则检索 / 生成待确认卡"]
    Tools --> Model
    Model -- "无工具调用<br/>且校验通过" --> Finalize["finalize_response<br/>输出脱敏、去重引用下发与持久化"]
```

- **跨端状态同步（Read-Time Context Reconciliation）**：针对用户在主站完成确认/取消后回到聊天窗口继续提问导致的上下文过期问题，每轮进入状态图前以 `1.5 s` 软超时并发回查会话内近期未决操作的最新终态，并以非持久化瞬态消息补入当轮上下文，既消除近因偏差又不污染历史 Checkpoint。
- **检索依据校验与有界自纠偏**：在 `call_model` 节点检测未调用 `search_rules` 却声称“已核实平台规则”的回答，自动拦截并强制触发一次有界 `search_rules` 检索后再作答；对模型工具参数校验错误限制单工具最多 1 次自纠偏重试，防止死循环。
- **管理端脱敏执行追踪**：仅对 `ADMIN` 角色下发节点耗时、工具状态与检索模式统计（`RetrievalTrace`），普通用户响应中完全省略 `traces` 字段且不记录用户输入原文。

## Hybrid RAG 混合检索与知识库版本隔离

### 1. 混合召回、重排序与多级故障降级

针对小规模规则语料下纯向量检索在精确业务术语、数字阈值及相近规则区分上的不足，构建四阶段检索链路：
1. **双路召回**：Qdrant `text-embedding-v4` 稠密向量检索 + 本地平滑正值 IDF 的 BM25 词法检索；
2. **RRF 融合**：采用倒数秩融合（`k = 10`）合并候选切片并按 `content_hash` 对齐校验；
3. **Cross-Encoder 重排序**：调用 `qwen3-rerank` 对融合候选精排，按开发集标定的分数门槛（`min_score = 0.40`）截断输出 Top-4 引用切片；
4. **超时预算与分级降级**：单次检索预算 `6.0 s`、整轮累计预算 `10.0 s`。重排超时或异常时自动回退至向量分数门槛过滤（`dense_fallback`），禁止未过滤的词法噪声直接透出；向量服务异常时由本地 BM25 候选送入重排兜底。

### 2. 跨服务规则热更新与回合级快照隔离

- **事务外向量生成**：Java MySQL 作为规则文档唯一真源（`files` 本地模式与 `managed` 托管模式显式隔离）。管理员发布或回滚规则时，Java 短事务 `TX1` 冻结版本清单并返回 `202`，后台任务在数据库事务外（`Propagation.NEVER`）调用 Python 生成向量并写入不可变物理点，索引就绪后由 `TX2` 单提交点切换激活版本，失败任务通过定时租约（`attempt_id`）自动退避重试。
- **防混读与增量哈希复用**：单轮问答开始时获取当前 `RuleSnapshot` 引用计数，整轮工具调用通过 Qdrant `HasIdCondition` 锁定同一批物理点 ID，避免并发发布导致同一轮回答混读新旧版本；切片按 SHA-256 内容哈希复用已有向量，无引用旧向量在版本切换与快照释放后安全回收。

## 评测集划分与实验结果

完整聚合实验报告存放在 [`evals/results/`](evals/results/)（仅公开聚合指标与配对统计，不展开留出集单题明细以防盲评污染）。

> **实验快照版本来源说明**：[`evals/results/`](evals/results/) 下三份冻结报告元数据中的 `git_sha: 0b0b2d0` 为实验执行时的父提交 `HEAD`——当时方向 A 混合检索与评测代码（`bm25.py`、`reranker.py`、`retrieval.py`、`retrieval_dev.json`、`retrieval_heldout.json`）在工作区完成后先执行了留出集盲评，完成盲评并冻结实验结果后，将对应实现提交为 `80a8e59`（早期评测脚本仅读取 `git rev-parse HEAD` 而未记录工作区未提交标记）。复现该组实验请检出 `80a8e59` 或当前 `master`。

### 1. 开发集 E0–E6 消融实验（`dev` 44 题 = 28 正例 + 16 负例）

按题共享查询向量对比各检索组件贡献（详见 [`evals/results/dev-ablation-e0-e6.md`](evals/results/dev-ablation-e0-e6.md)）：

| 实验组 | 方案配置 | 正例 `Hit@1` | 正例 `Recall@4` | 正例 `MRR@4` | 越界空召回率 |
| --- | --- | ---: | ---: | ---: | ---: |
| `E0` | 纯向量基线（`dense`, `min_score=0.45`） | 46.4% | 73.2% | 0.601 | 37.5% |
| `E1` | 本地平滑 `BM25` 独立检索 | 64.3% | 66.1% | 0.679 | 50.0% |
| `E2` | 关闭阈值的纯向量 Top-8 召回 | 46.4% | 73.2% | 0.601 | 0.0% |
| `E3` | 双路混合检索（`BM25 + Dense RRF`, 无重排） | 60.7% | 89.3% | 0.741 | 25.0% |
| `E4` | 纯向量 Top-8 召回 + `qwen3-rerank`（`>=0.40`） | 67.9% | 92.9% | 0.801 | 50.0% |
| `E5` | **混合召回 + `qwen3-rerank`**（线上候选，双路并集召回 `98.2%`） | **67.9%** | **92.9%** | **0.801** | **50.0%** |
| `E6` | 全语料 17 切片直接送入重排（小语料上限参照组） | 71.4% | 96.4% | 0.833 | 50.0% |

> **消融观察与 BM25 独立收益边界**：
> 1. 在**未引入重排**时，双路混合检索（`E3`）将 Top-4 召回率从纯向量的 `73.2%` / 纯 BM25 的 `66.1%` 提升至 `89.3%`（双路并集召回 `98.2%`），但越界空召回跌至 `25.0%`；引入重排序与 `0.40` 分数门槛（`E5`）后同时拉升了首条命中率与越界过滤。
> 2. 在**引入重排后**，`E4`（纯向量 Top-8 + 重排）与 `E5`（混合召回 + 重排）在当前开发集四项主要指标上持平（留出集上 `bm25_unique_hits = 0`），原因在于当前规则库仅有 **17 个切片**，纯向量 Top-8 已覆盖了绝大多数候选（留出集 `dense_recall_at_8 = 97.4%`）。当前保留 BM25 + RRF 主要用于：① 向量服务异常时提供零外部网络依赖的本地词法召回降级通道；② 为后续规则库扩展至百/千切片级（Top-8 无法再近似覆盖全库）预留精确术语召回通路。在当前 17 切片规模下，重排序（Rerank）贡献了主要精排增益，BM25 在重排之上的独立增量收益仍需在更大语料规模下验证。

### 2. 留出集单次盲评检索质量（`heldout` 68 题 = 38 正例 + 30 负例，零 `family_id` 重叠）

参数冻结后在留出集上与纯向量基线做单次配对比较（详见 [`evals/results/heldout-gate-a-summary.md`](evals/results/heldout-gate-a-summary.md)）：

| 留出集 (`heldout`) 质量指标 | 纯向量基线 (`dense`) | 混合检索 + 重排 (`hybrid_rerank`) | 变化幅度 |
| --- | ---: | ---: | --- |
| 域内正例 `Hit@1`（38 题） | 71.1% (`27/38`) | **84.2% (`32/38`)** | **+13.2 个百分点**（5 胜 0 负 33 平） |
| 域内正例 `MRR@4`（38 题） | 0.816 | **0.895** | `+0.079` |
| 域内正例 `Recall@4`（38 题） | 89.5% (`34/38`) | **93.4%** | `+3.9 个百分点` |
| 域内正例 `AllRequired@4`（38 题） | 84.2% (`32/38`) | **92.1% (`35/38`)** | `+7.9 个百分点` |
| 越界负例空召回率（30 题总计） | 36.7% (`11/30`) | **56.7% (`17/30`)** | `+20.0 个百分点`（0 新增误放行） |
| ├ 常规 / 弱诱饵越界（6 + 9 题） | — | **100.0% (`15/15`)** | 全部在检索层空召回拦截 |
| └ 高词面重合强诱饵越界（15 题） | 0.0% (`0/15`) | **13.3% (`2/15`)** | 检索层仍易召回相近业务条款 |

### 3. 开发集串行交错延迟基准（`dev` 44 题 × 2 轮正反交错 = 88 样本/模式）

为消除网络抖动与先后顺序偏差，在开发集预热后按正反交错顺序串行测量两轮（详见 [`evals/results/dev-interleaved-latency.md`](evals/results/dev-interleaved-latency.md)）：

| 延迟与稳定性指标（每模式 88 次查询） | `bm25` | `dense` | `hybrid` | `hybrid_rerank` |
| --- | ---: | ---: | ---: | ---: |
| `P50` 延迟 | 0.3 ms | 117.3 ms | 116.8 ms | **312.4 ms** |
| `P95` 延迟 | 0.6 ms | 285.0 ms | 279.5 ms | **502.5 ms**（较 `dense` `+217.6 ms`） |
| 错误 / 超时 / 触发降级次数 | 0 | 0 | 0 | **0**（两轮重排共消耗 `89,258` Tokens） |

### 4. 评测结论、门禁取舍与已知限制

- **未达预设 `29/30` 严格越界门槛的取舍说明**：`evals/retrieval_eval.py` 中预设的严格工程门禁包含 `oos_minimum >= 29/30`，当前 `hybrid_rerank` 在留出集上的越界空召回率为 `17/30（56.7%）`，该单项检查为 `false`（其余 6 项门禁指标——域内 `Hit@1`、`MRR@4`、`Recall@4`、`AllRequired@4`、越界不退化及强诱饵零新增误放行均为 `true`）。我们保留了 `29/30` 原始门禁代码而未事后调低标准，同时仍将 `hybrid_rerank` 设为当前默认模式，依据是：其在域内正例上 5 胜 0 负、越界拦截亦显著优于纯向量（`11/30 → 17/30`），而剩余 `13/15` 道包含大量“预约/候补/退票”业务词的强诱饵越界题，由系统提示词的证据边界约束（条款未涵盖时明确拒答）承担第二道防线。后续迭代计划在检索前评估轻量领域意图路由或 NLI 相关性判别。
- **样本统计显著性边界**：留出集 38 道正例配对比较（5 胜 0 负 33 平）按 29 个问题家族做 Bootstrap（2,000 次重采样）得到的 `Hit@1` 提升 95% 置信区间为 `[+2.9%, +25.0%]`、`MRR@4` 为 `[+1.3%, +15.4%]`；但受限于正例样本量，精确双侧 McNemar 检验 `p = 0.0625`，尚未跨过 `0.05` 显著性阈值，需区别“当前样本上的确定改善”与统计显著性结论。

### 5. 28 题真实模型端到端业务评测

在确定性业务沙盒 + 真实 `qwen-plus` + Docker Qdrant（17 个规则切片）环境下覆盖 6 类任务（活动查询、规则术语直查、规则改写问答、写操作准备、越界拒答、参数纠偏）：提示词单变量修复后总通过率由初始基线的 **75.0%（`21/28`）** 提升至 **85.7%（`24/28`）**（盲评子集 `8/10`）；在包含引用检查条件的 24 道评测用例上，**引用约束通过率为 100.0%（`24/24`）**（校验预期规则来源命中及“应引则引、禁引则不引”约束）。

## 目录结构

```text
agent-service/
├── app/
│   ├── agent/        # LangGraph 状态图、提示词、读时对账、输出脱敏与执行追踪
│   ├── api/          # 同源 BFF 鉴权、会话流式接口、确定性确认/拒绝路由、内部规则同步接口
│   ├── auth/         # 内存 SessionStore 与 Origin / CSRF 校验依赖
│   ├── clients/      # LocalHub Java 核心接口异步 HTTP 客户端
│   ├── rag/          # 规则切分、向量化、本地平滑 BM25、百炼 Rerank 与四模式检索编排器
│   ├── storage/      # SQLite 会话、消息、待确认引用与追踪存储
│   └── tools/        # 6 个只读业务工具、2 个待确认状态工具与 search_rules 规则检索工具
├── evals/            # 28 题端到端沙盒评测与 112 题独立检索评测套件
├── knowledge/        # 本地文件模式默认规则文档（4 篇 / 17 个切片）
├── scripts/          # 规则导入、健康冒烟与评测命令行脚本
├── static/           # 原生 ES Module 流式对话与确认卡片前端页
└── tests/            # 424 项离线单元、并发隔离与故障降级回归测试
```

## 本地运行与测试

### 1. 环境准备与配置

启动主仓库 Java 服务（`127.0.0.1:8080`）及本地 Qdrant 容器（`127.0.0.1:6333`）：

```powershell
docker run -d --name localhub-qdrant -p 6333:6333 qdrant/qdrant:latest
```

复制 `.env.example` 为 `.env`（已被 Git 忽略），填入百炼 `DASHSCOPE_API_KEY`（若启用 `RULE_SOURCE_MODE=managed` 托管规则同步，需与 Java 端配置一致的 `LOCALHUB_INTERNAL_TOKEN`）：

```powershell
Copy-Item .env.example .env
uv sync --locked
```

### 2. 导入规则知识库并启动服务

```powershell
# 本地文件模式下幂等导入规则切片至 Qdrant
uv run --locked python scripts/ingest_rules.py

# 启动 FastAPI + LangGraph 服务（默认端口 8000）
uv run --locked uvicorn app.main:app --host 127.0.0.1 --port 8000
```

浏览器访问 `http://127.0.0.1:8000` 即可打开智能活动助手流式交互页（或由 `http://127.0.0.1:5173` 主站导航进入）。

### 3. 运行测试与评测

```powershell
# 运行全量 424 项离线单元测试（无需外部网络与真实 API Key）
uv run --locked pytest -q

# 运行依赖健康检查（需已启动 Java 服务、Qdrant 并配置 .env）
uv run --locked python scripts/smoke_check.py

# 复现开发集 E0–E6 检索消融实验与串行交错延迟基准（输出至 evals/results）
uv run --locked python scripts/run_retrieval_evals.py --ablation-dev --out-dir evals/results
uv run --locked python scripts/run_retrieval_evals.py --latency-benchmark --out-dir evals/results

# 运行 28 题端到端沙盒评测（--split all 运行完整 28 题；日常调优用 --split dev 仅运行 18 道开发集）
uv run --locked python scripts/run_evals.py --split all
```
