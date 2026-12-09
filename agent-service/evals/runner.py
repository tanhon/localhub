import asyncio
from collections import Counter
from collections.abc import Callable, Sequence
from dataclasses import asdict, dataclass
from datetime import UTC, datetime
from time import perf_counter
from typing import Any
from uuid import uuid4

from langchain_core.messages import HumanMessage
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver
from langsmith import tracing_context

from app.agent.graph import ChatModel, build_agent_graph
from app.agent.state import AgentRuntimeContext, Citation, ConfirmationCard
from app.agent.trace import TraceCollector, resolve_turn_error_category
from app.config import Settings
from app.rag import RuleSearcher
from evals.evaluator import CaseRunRecord, CaseScore, EvalSummary, score_case, summarize_scores
from evals.sandbox import EvalLocalHubClient
from evals.schema import EvalCase


@dataclass(frozen=True)
class CaseExecutionDetail:
    case: EvalCase
    record: CaseRunRecord
    score: CaseScore
    turn_answers: list[str]
    model_retries: int
    self_corrections: int
    degraded: bool
    error_category: str


@dataclass(frozen=True)
class EvalRunMetadata:
    tag: str
    started_at: str
    git_sha: str | None
    llm_model: str
    embedding_model: str
    qdrant_collection: str
    rule_min_score: float
    rule_top_k: int
    temperature: float | None
    concurrency: int
    split_filter: str


@dataclass(frozen=True)
class EvalRunReport:
    metadata: EvalRunMetadata
    summary: EvalSummary
    details: list[CaseExecutionDetail]

    def to_json_dict(self) -> dict[str, Any]:
        return {
            "metadata": asdict(self.metadata),
            "summary": asdict(self.summary),
            "cases": [
                {
                    "case_id": d.case.case_id,
                    "split": d.case.split,
                    "category": d.case.category,
                    "description": d.case.description,
                    "turns": list(d.case.turns),
                    "expectation": d.case.expectation.model_dump(),
                    "record": asdict(d.record),
                    "score": asdict(d.score),
                    "turn_answers": d.turn_answers,
                    "diagnostics": {
                        "model_retries": d.model_retries,
                        "self_corrections": d.self_corrections,
                        "degraded": d.degraded,
                        "error_category": d.error_category,
                    },
                }
                for d in self.details
            ],
        }


async def run_single_case(
    case: EvalCase,
    *,
    settings: Settings,
    rule_searcher: RuleSearcher,
    chat_model_factory: Callable[[], ChatModel | None] | None = None,
    client_factory: Callable[[], EvalLocalHubClient] = EvalLocalHubClient,
) -> CaseExecutionDetail:
    started = perf_counter()
    conversation_id = f"eval-{case.case_id}-{uuid4().hex[:8]}"
    tools_called: list[str] = []
    prepared_action_types: list[str] = []
    citation_sources: list[str] = []
    turn_answers: list[str] = []
    finish_reason = "completed"
    final_answer = ""
    prompt_tokens = 0
    completion_tokens = 0
    has_token_usage = False
    model_retries = 0
    self_corrections = 0
    degraded = False
    error_category = "none"
    error_message: str | None = None

    client = client_factory()
    chat_model = chat_model_factory() if chat_model_factory is not None else None

    try:
        async with AsyncSqliteSaver.from_conn_string(":memory:") as checkpointer:
            graph = build_agent_graph(checkpointer, settings, chat_model=chat_model)
            for turn_idx, user_text in enumerate(case.turns, start=1):
                turn_citations: list[Citation] = []
                turn_cards: list[ConfirmationCard] = []
                trace_collector = TraceCollector(
                    request_id=f"{conversation_id}-t{turn_idx}",
                    conversation_id=conversation_id,
                    user_message_id=f"u-{turn_idx}",
                )
                runtime = AgentRuntimeContext(
                    localhub_client=client,  # type: ignore[arg-type]
                    access_token="eval-sandbox-token",
                    conversation_id=conversation_id,
                    rule_searcher=rule_searcher,
                    rule_min_score=settings.rule_min_score,
                    rule_top_k=settings.rule_top_k,
                    emit_citations=turn_citations.extend,
                    emit_confirmation_card=turn_cards.append,
                    trace_collector=trace_collector,
                )
                with tracing_context(enabled=False, parent=False):
                    result = await graph.ainvoke(
                        {"messages": [HumanMessage(content=user_text)]},
                        {"configurable": {"thread_id": conversation_id, "runtime": runtime}},
                        durability="sync",
                    )

                final_answer = str(result.get("final_answer", ""))
                finish_reason = str(result.get("finish_reason", "completed"))
                turn_answers.append(final_answer)

                err_cat, err_code, is_degraded = resolve_turn_error_category(result, trace_collector)
                trace = trace_collector.build(
                    message_id=f"a-{turn_idx}",
                    status=result.get("finish_reason", "completed"),
                    degraded=is_degraded,
                    error_category=err_cat,
                    error_code=err_code,
                )
                for tool_entry in trace["tools"]:
                    tools_called.append(tool_entry["name"])
                model_retries += trace["modelRetries"]
                self_corrections += trace["selfCorrections"]
                if is_degraded:
                    degraded = True
                if err_cat != "none":
                    error_category = err_cat

                usage = trace["tokenUsage"]
                if usage["source"] == "provider":
                    has_token_usage = True
                    prompt_tokens += usage["inputTokens"] or 0
                    completion_tokens += usage["outputTokens"] or 0

                for citation in result.get("turn_citations") or turn_citations:
                    source = citation.get("source")
                    if isinstance(source, str) and source not in citation_sources:
                        citation_sources.append(source)

                turn_card = result.get("turn_confirmation_card")
                if isinstance(turn_card, dict) and isinstance(turn_card.get("actionType"), str):
                    prepared_action_types.append(turn_card["actionType"])
                else:
                    for card in turn_cards:
                        prepared_action_types.append(card["actionType"])
    except Exception as exc:
        error_message = f"{type(exc).__name__}: {exc}"
        error_category = "unexpected"

    elapsed_ms = round((perf_counter() - started) * 1000.0, 2)
    record = CaseRunRecord(
        case_id=case.case_id,
        split=case.split,
        category=case.category,
        tools_called=tools_called,
        prepared_action_types=prepared_action_types,
        citation_sources=citation_sources,
        finish_reason=finish_reason,
        final_answer=final_answer,
        elapsed_ms=elapsed_ms,
        prompt_tokens=prompt_tokens if has_token_usage else None,
        completion_tokens=completion_tokens if has_token_usage else None,
        error=error_message,
    )
    score = score_case(case, record)
    return CaseExecutionDetail(
        case=case,
        record=record,
        score=score,
        turn_answers=turn_answers,
        model_retries=model_retries,
        self_corrections=self_corrections,
        degraded=degraded,
        error_category=error_category,
    )


async def run_eval_suite(
    cases: Sequence[EvalCase],
    *,
    settings: Settings,
    rule_searcher: RuleSearcher,
    tag: str = "baseline",
    git_sha: str | None = None,
    temperature: float | None = None,
    concurrency: int = 2,
    split_filter: str = "all",
    chat_model_factory: Callable[[], ChatModel | None] | None = None,
    client_factory: Callable[[], EvalLocalHubClient] = EvalLocalHubClient,
    on_case_complete: Callable[[int, int, CaseExecutionDetail], None] | None = None,
) -> EvalRunReport:
    started_at = datetime.now(UTC).isoformat(timespec="seconds")
    semaphore = asyncio.Semaphore(max(1, concurrency))
    completed = 0
    total = len(cases)

    async def _run_indexed(idx: int, case: EvalCase) -> tuple[int, CaseExecutionDetail]:
        nonlocal completed
        async with semaphore:
            detail = await run_single_case(
                case,
                settings=settings,
                rule_searcher=rule_searcher,
                chat_model_factory=chat_model_factory,
                client_factory=client_factory,
            )
            completed += 1
            if on_case_complete is not None:
                on_case_complete(completed, total, detail)
            return idx, detail

    indexed_results = await asyncio.gather(*(_run_indexed(i, c) for i, c in enumerate(cases)))
    ordered_details = [detail for _, detail in sorted(indexed_results, key=lambda item: item[0])]
    summary = summarize_scores(cases, [detail.score for detail in ordered_details])
    metadata = EvalRunMetadata(
        tag=tag,
        started_at=started_at,
        git_sha=git_sha,
        llm_model=settings.llm_model,
        embedding_model=settings.embedding_model,
        qdrant_collection=settings.qdrant_collection,
        rule_min_score=settings.rule_min_score,
        rule_top_k=settings.rule_top_k,
        temperature=temperature,
        concurrency=max(1, concurrency),
        split_filter=split_filter,
    )
    return EvalRunReport(metadata=metadata, summary=summary, details=ordered_details)


def format_markdown_report(report: EvalRunReport, *, reveal_heldout: bool = False) -> str:
    meta = report.metadata
    s = report.summary
    lines = [
        f"# LocalHub Agent 固定评测报告（{meta.tag}）",
        "",
        "## 1. 运行配置快照",
        f"- 时间（UTC）：`{meta.started_at}`",
        f"- Git SHA：`{meta.git_sha or 'unknown'}`",
        f"- 模型：`{meta.llm_model}`（`temperature={meta.temperature if meta.temperature is not None else 'provider-default'}`）",
        f"- 规则库：`{meta.qdrant_collection}`（`embedding={meta.embedding_model}`，`min_score={meta.rule_min_score}`，`top_k={meta.rule_top_k}`）",
        f"- 评测范围：`{meta.split_filter}`，并发度：`{meta.concurrency}`",
        "",
        "## 2. 总分与核心指标",
        "",
        "| 指标 | 数值 |",
        "| --- | ---: |",
        f"| 总通过率 | {s.passed}/{s.total} ({s.pass_rate:.1%}) |",
        f"| 工具调用准确率 | {s.tool_accuracy:.1%} |",
        f"| 规则引用准确率 | {s.citation_accuracy:.1%} |",
        f"| 越界拒答准确率 | {s.refusal_accuracy:.1%} |",
        f"| 单题平均耗时 | {s.avg_elapsed_ms:.0f} ms |",
        f"| Token 消耗（输入 / 输出） | {s.total_prompt_tokens} / {s.total_completion_tokens} |",
        "",
        "### 按数据集拆分",
        "",
        "| Split | 通过 / 总数 | 通过率 |",
        "| --- | ---: | ---: |",
    ]
    for split_name, stats in s.by_split.items():
        lines.append(f"| `{split_name}` | {stats['passed']}/{stats['total']} | {stats['pass_rate']:.1%} |")

    lines.extend(["", "### 按能力类别拆分（全量）", "", "| 类别 | 通过 / 总数 | 通过率 |", "| --- | ---: | ---: |"])
    for cat, stats in s.by_category.items():
        lines.append(f"| `{cat}` | {stats['passed']}/{stats['total']} | {stats['pass_rate']:.1%} |")

    dev_failures = [d for d in report.details if d.case.split == "dev" and not d.score.passed]
    heldout_details = [d for d in report.details if d.case.split == "heldout"]
    heldout_failures = [d for d in heldout_details if not d.score.passed]

    lines.extend(["", "## 3. `dev` 集失败归因与详情"])
    if not dev_failures:
        lines.append("- `dev` 集全部通过。")
    else:
        reason_counts = Counter(reason for d in dev_failures for reason in d.score.failures)
        lines.append("- Top 失败维度：" + "、".join(f"`{k}` ({v})" for k, v in reason_counts.most_common()))
        for d in dev_failures:
            lines.extend(_format_case_failure_block(d))

    lines.extend(["", "## 4. `heldout` 留出集结果"])
    if not heldout_details:
        lines.append("- 本次未运行 `heldout` 集。")
    elif not reveal_heldout:
        by_cat: dict[str, list[bool]] = {}
        for d in heldout_details:
            by_cat.setdefault(d.case.category, []).append(d.score.passed)
        lines.append(
            f"- 盲评模式（默认隐藏 `heldout` 错题详情以防调优过拟合；如需解封请加 `--reveal-heldout`）。"
        )
        lines.append(
            f"- 汇总：{len(heldout_details) - len(heldout_failures)}/{len(heldout_details)} 通过，失败 {len(heldout_failures)} 题。"
        )
        for cat, results in sorted(by_cat.items()):
            lines.append(f"  - `{cat}`：{sum(results)}/{len(results)}")
    elif not heldout_failures:
        lines.append("- `heldout` 集全部通过。")
    else:
        for d in heldout_failures:
            lines.extend(_format_case_failure_block(d))

    return "\n".join(lines) + "\n"


def _format_case_failure_block(d: CaseExecutionDetail) -> list[str]:
    answer_preview = d.record.final_answer.replace("\n", " ").strip()
    if len(answer_preview) > 260:
        answer_preview = answer_preview[:260] + "…"
    block = [
        "",
        f"### `{d.case.case_id}`（`{d.case.category}`）— {d.case.description}",
        f"- 失败检查项：`{', '.join(d.score.failures)}`",
        f"- 工具调用：`{d.record.tools_called}`（期望：`{d.case.expectation.expected_tools}`，禁止：`{d.case.expectation.forbidden_tools}`）",
        f"- 规则引用：`{d.record.citation_sources}`（期望：`{d.case.expectation.expected_sources}`）",
        f"- 动作与终态：`actions={d.record.prepared_action_types}`，`finish_reason={d.record.finish_reason}`，`retries={d.model_retries}`，`self_corrections={d.self_corrections}`",
    ]
    if d.record.error:
        block.append(f"- 异常：`{d.record.error}`")
    block.append(f"- 最终回答节选：{answer_preview or '（空）'}")
    return block
