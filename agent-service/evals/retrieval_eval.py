"""规则检索离线计分、配对比较与盲评报告。"""

import json
import math
import random
from collections import defaultdict
from collections.abc import Sequence
from dataclasses import asdict, dataclass
from statistics import mean
from time import perf_counter
from typing import get_args

from qdrant_client import QdrantClient

from app.config import RetrievalMode
from app.rag import (
    AsyncDashScopeEmbeddingClient, HybridRulesRetriever, RetrievalTrace, RuleChunk, RuleSearcher,
    RuleSearchUnavailableError, TraceableRuleSearcher,
)
from app.rag.retrieval import CandidateDiagnostics
from evals.retrieval_schema import Category, RetrievalCase, Split


PRODUCTION_MODES = get_args(RetrievalMode)
EXPERIMENTS = {
    "e0": {"mode": "dense"},
    "e1": {"mode": "bm25"},
    "e2": {"mode": "dense", "dense_unthresholded": True, "recall_limit": 8},
    "e3": {"mode": "hybrid"},
    "e4": {"mode": "hybrid_rerank", "dense_rerank_only": True},
    "e5": {"mode": "hybrid_rerank"},
    "e6": {"mode": "hybrid_rerank", "rerank_all": True},
}


class SharedQueryEmbedder(AsyncDashScopeEmbeddingClient):
    """仅在逐题串行的开发集消融中使用，进入下一题即替换上一题向量。"""

    _previous: tuple[str, list[float]] | None = None

    async def embed_query(self, text: str, timeout_seconds: float | None = None) -> list[float]:
        if self._previous is None or text != self._previous[0]:
            self._previous = (text, await super().embed_query(text, timeout_seconds))
        return self._previous[1]


@dataclass(frozen=True)
class RetrievalRecord:
    case: RetrievalCase
    returned_sources: Sequence[str]
    latency_ms: float
    error: bool = False
    degraded: bool = False
    # None 表示检索器没有提供这一路诊断，空序列表示实际召回 0 条。
    diagnostics: CandidateDiagnostics | None = None
    telemetry: RetrievalTrace | None = None
    timed_out: bool = False


def verify_qdrant_corpus_consistency(
    qdrant_client: QdrantClient, collection_name: str, chunks: Sequence[RuleChunk],
) -> None:
    expected = {chunk.point_id: chunk.content_hash for chunk in chunks}
    actual = {}
    offset = None
    while True:
        points, offset = qdrant_client.scroll(
            collection_name, offset=offset, limit=100, with_payload=["content_hash"], with_vectors=False,
        )
        for point in points:
            actual[str(point.id)] = (point.payload or {}).get("content_hash")
        if offset is None:
            break
    if actual != expected:
        missing = len(expected.keys() - actual.keys())
        extra = len(actual.keys() - expected.keys())
        changed = sum(expected[k] != actual[k] for k in expected.keys() & actual.keys())
        raise ValueError(f"Qdrant 语料不一致，缺少 {missing}，多余 {extra}，哈希不符 {changed}")


async def run_retrieval_cases(
    cases: Sequence[RetrievalCase], retriever: RuleSearcher, *, top_k: int = 4, mode: str | None = None,
    dense_unthresholded: bool = False,
) -> list[RetrievalRecord]:
    options = dict(EXPERIMENTS.get(mode, {"mode": mode}))
    if dense_unthresholded:
        options["dense_unthresholded"] = True
    records = []
    for case in cases:
        trace = diagnostics = None
        error = timed_out = False
        start = perf_counter()
        try:
            if isinstance(retriever, TraceableRuleSearcher):
                result = await retriever.search_with_trace(case.query, top_k=top_k, **options)
                hits, trace, diagnostics = result.hits, result.telemetry, result.candidate_diagnostics
            else:
                hits = await retriever.search(case.query, top_k=top_k)
        except (RuleSearchUnavailableError, TimeoutError) as exc:
            hits, error = [], True
            if isinstance(exc, RuleSearchUnavailableError):
                trace = exc.telemetry
            else:
                timed_out = True
        elapsed = (perf_counter() - start) * 1000
        if trace:
            timed_out = any(
                reason.endswith("_TIMEOUT") or reason == "RETRIEVAL_BUDGET_EXHAUSTED"
                for reason in trace["fallbackReasons"]
            )
        records.append(RetrievalRecord(
            case, [hit["source"] for hit in hits], elapsed, error=error, degraded=bool(trace and trace["degraded"]),
            telemetry=trace, diagnostics=diagnostics, timed_out=timed_out,
        ))
    return records


async def run_ablation_dev(
    cases: Sequence[RetrievalCase], retriever: HybridRulesRetriever, *, dense_unthresholded: bool = False,
) -> dict[str, list[RetrievalRecord]]:
    if any(c.split != "dev" for c in cases):
        raise ValueError("消融实验仅支持开发集")
    runs = {name: [] for name in EXPERIMENTS}
    for case in cases:
        for name, records in runs.items():
            records.extend(await run_retrieval_cases(
                [case], retriever, mode=name, dense_unthresholded=name == "e5" and dense_unthresholded,
            ))
    return runs


def latency_summary(records: Sequence[RetrievalRecord]) -> dict:
    values = sorted(r.latency_ms for r in records)
    return {
        "count": len(values), "p50_ms": _nearest_rank(values, 0.50),
        "p95_ms": _nearest_rank(values, 0.95), "avg_ms": mean(values),
        "normal": sum(not r.degraded and not r.error for r in records),
        "degraded": sum(r.degraded and not r.error for r in records),
        "errors": sum(r.error for r in records), "timeouts": sum(r.timed_out for r in records),
        "rerank_total_tokens": sum(r.telemetry["rerankTotalTokens"] or 0 for r in records if r.telemetry),
    }


async def run_latency_benchmark(cases: Sequence[RetrievalCase], retriever: HybridRulesRetriever) -> dict:
    if not cases or any(c.split != "dev" for c in cases):
        raise ValueError("交错延迟测试需要开发集")
    warmup = []
    for mode in PRODUCTION_MODES:
        warmup.extend(await run_retrieval_cases(cases[:1], retriever, mode=mode))
    combined = {mode: [] for mode in PRODUCTION_MODES}
    rounds = []
    for order in (PRODUCTION_MODES, PRODUCTION_MODES[::-1]):
        current = {mode: [] for mode in order}
        for case in cases:
            for mode in order:
                current[mode].extend(await run_retrieval_cases([case], retriever, mode=mode))
        for mode in order:
            combined[mode].extend(current[mode])
        rounds.append({mode: latency_summary(current[mode]) for mode in order})
    summaries = {mode: latency_summary(records) for mode, records in combined.items()}
    tokens = sum(item["rerank_total_tokens"] for item in summaries.values())
    warmup_summary = latency_summary(warmup)
    return {
        "rounds": rounds, "combined": summaries,
        "warmup": warmup_summary, "rerank_total_tokens": tokens,
        "rerank_total_tokens_including_warmup": tokens + warmup_summary["rerank_total_tokens"],
    }


def _covered(groups: list[list[str]], sources: Sequence[str]) -> set[int]:
    found = set(sources)
    return {i for i, group in enumerate(groups) if not found.isdisjoint(group)}


def _candidate_scores(groups: list[list[str]], diagnostics: CandidateDiagnostics) -> dict:
    scores = {}
    covered = {}
    for name in ("dense", "bm25", "rrf"):
        sources = getattr(diagnostics, name)
        if sources is not None:
            covered[name] = _covered(groups, list(dict.fromkeys(sources))[:8])
            scores[f"{name}_recall_at_8"] = len(covered[name]) / len(groups)
    if "dense" in covered and "bm25" in covered:
        scores["union_recall"] = len(covered["dense"] | covered["bm25"]) / len(groups)
        # 同一 OR 组的不同来源不能重复算作 BM25 的独有贡献。
        scores["bm25_unique_hits"] = len(covered["bm25"] - covered["dense"])
    return scores


def score_record(record: RetrievalRecord) -> dict:
    case = record.case
    sources = [] if record.error else list(dict.fromkeys(record.returned_sources))
    scores = {"retrieval_error_rate": int(record.error), "degradation_rate": int(record.degraded)}
    if case.answerability == "none":
        rejected = int(not record.error and not sources)
        scores["oos_rejection_rate"] = rejected
        scores["false_acceptance_rate"] = int(bool(sources))
        if case.category == "hard_oos":
            scores["hard_oos_rejection_rate"] = rejected
        return scores

    groups = case.required_source_groups
    relevant = {s for group in groups for s in group}
    covered = _covered(groups, sources[:4])
    first = next((i for i, s in enumerate(sources[:4], 1) if s in relevant), None)
    scores.update(
        hit_at_1=int(first == 1),
        recall_at_4=len(covered) / len(groups),
        mrr_at_4=1 / first if first else 0,
        all_required_at_4=int(len(covered) == len(groups)),
        returned_precision=len(relevant.intersection(sources)) / len(sources) if sources else 0,
        positive_empty_rate=int(not record.error and not sources),
    )
    if record.diagnostics is not None:
        scores.update(_candidate_scores(groups, record.diagnostics))
    return scores


def _nearest_rank(ordered: list[float], quantile: float) -> float:
    return ordered[math.ceil(quantile * len(ordered)) - 1]


def aggregate_metrics(records: Sequence[RetrievalRecord]) -> dict:
    """每项只统计适用的题目，BM25 独有命中为证据组总数。"""
    samples = defaultdict(list)
    for record in records:
        for name, value in score_record(record).items():
            samples[name].append(value)
    latencies = sorted(r.latency_ms for r in records)
    positives = sum(r.case.answerability != "none" for r in records)
    metrics = {"count": len(records), "positives": positives, "negatives": len(records) - positives}
    for name, values in samples.items():
        metrics[name] = sum(values) if name == "bm25_unique_hits" else mean(values)
    if latencies:
        metrics.update(
            avg_ms=mean(latencies),
            p50_ms=_nearest_rank(latencies, 0.50),
            p95_ms=_nearest_rank(latencies, 0.95),
        )
    return metrics


def exact_mcnemar_p_value(wins: int, losses: int) -> float:
    n = wins + losses
    tail = sum(math.comb(n, k) for k in range(min(wins, losses) + 1))
    return min(1.0, 2 * tail / (2 ** n))


def _align(baseline: Sequence[RetrievalRecord], candidate: Sequence[RetrievalRecord]):
    def index(records):
        indexed = {r.case.case_id: r for r in records}
        if len(indexed) != len(records):
            raise ValueError("配对评测含重复题号")
        return indexed

    left, right = index(baseline), index(candidate)
    if left.keys() != right.keys() or any(left[k].case != right[k].case for k in left):
        raise ValueError("配对评测必须使用完全相同的题目")
    return [(left[k], right[k]) for k in sorted(left)]


_PAIRED_METRICS = ("hit_at_1", "recall_at_4", "mrr_at_4")
_BOOTSTRAP_SAMPLES = 2000
_SEED = 42


def compare_paired_runs(
    baseline_records: Sequence[RetrievalRecord], candidate_records: Sequence[RetrievalRecord],
) -> dict:
    families = defaultdict(list)
    wins = losses = ties = 0
    for base, candidate in _align(baseline_records, candidate_records):
        if base.case.answerability == "none":
            continue
        before, after = score_record(base), score_record(candidate)
        delta = tuple(after[key] - before[key] for key in _PAIRED_METRICS)
        families[base.case.family_id].append(delta)
        wins += delta[0] > 0
        losses += delta[0] < 0
        ties += delta[0] == 0
    if not families:
        raise ValueError("配对统计需要正例")

    # 每次整族有放回抽样，同一次抽样对三项指标共用，仍按题数加权。
    clusters = list(families.values())
    rng = random.Random(_SEED)
    samples = {name: [] for name in _PAIRED_METRICS}
    for _ in range(_BOOTSTRAP_SAMPLES):
        drawn = rng.choices(clusters, k=len(clusters))
        rows = [delta for family in drawn for delta in family]
        for i, name in enumerate(_PAIRED_METRICS):
            samples[name].append(math.fsum(row[i] for row in rows) / len(rows))

    intervals = {}
    for name, values in samples.items():
        values.sort()
        intervals[name] = (_nearest_rank(values, 0.025), _nearest_rank(values, 0.975))
    return {
        "wins": wins, "losses": losses, "ties": ties,
        "p_value": exact_mcnemar_p_value(wins, losses),
        "deltas": {
            name: mean(row[i] for cluster in clusters for row in cluster)
            for i, name in enumerate(_PAIRED_METRICS)
        },
        "ci_95": intervals,
        "family_count": len(clusters), "seed": _SEED, "bootstrap_samples": _BOOTSTRAP_SAMPLES,
    }


def evaluate_gate_a(
    baseline_records: Sequence[RetrievalRecord], candidate_records: Sequence[RetrievalRecord],
) -> dict:
    pairs = _align(baseline_records, candidate_records)
    base = aggregate_metrics(baseline_records)
    candidate = aggregate_metrics(candidate_records)
    if (base["positives"] != 38 or base["negatives"] != 30
            or any(r.case.split != "heldout" for r in baseline_records)
            or sum(r.case.category == "hard_oos" for r in baseline_records) != 15):
        raise ValueError("门禁 A 需要完整盲评集")
    paired = compare_paired_runs(baseline_records, candidate_records)
    net = paired["wins"] - paired["losses"]
    new_acceptances = sum(
        score_record(after)["false_acceptance_rate"] > score_record(before)["false_acceptance_rate"]
        for before, after in pairs if before.case.category == "hard_oos"
    )
    checks = {
        "oos_minimum": candidate["oos_rejection_rate"] >= 29 / 30,
        "oos_non_regression": candidate["oos_rejection_rate"] >= base["oos_rejection_rate"],
        "hard_oos_no_new_acceptance": new_acceptances == 0,
        "hit_at_1_net_wins": net >= 2,
    }
    for name in ("recall_at_4", "all_required_at_4", "mrr_at_4"):
        checks[name] = candidate[name] >= base[name]
    return {
        "engineering_passed": all(checks.values()),
        "statistically_significant": paired["p_value"] < 0.05,
        "checks": checks, "net_wins": net, "hard_oos_new_false_acceptances": new_acceptances,
        "paired": paired,
    }



@dataclass(frozen=True)
class RetrievalReport:
    split: Split
    manifest: dict
    records: Sequence[RetrievalRecord]
    paired: dict | None = None
    baseline_metrics: dict | None = None
    gate_a: dict | None = None


def _report_data(report: RetrievalReport, reveal_heldout: bool) -> dict:
    """两种输出共用同一份白名单，盲评时不构造明细。"""
    if any(r.case.split != report.split for r in report.records):
        raise ValueError("报告中混入其他分集")
    data = {
        "split": report.split,
        "manifest": {k: report.manifest[k] for k in ("git_sha", "corpus_hash", "dataset_hash", "config")},
        "metrics": aggregate_metrics(report.records),
        "by_category": {
            category: aggregate_metrics([r for r in report.records if r.case.category == category])
            for category in get_args(Category)
        },
    }
    if report.paired is not None:
        paired = report.paired
        data["paired"] = {
            k: paired[k] for k in ("wins", "losses", "ties", "p_value", "family_count", "seed", "bootstrap_samples")
        }
        for key in ("deltas", "ci_95"):
            data["paired"][key] = {m: paired[key][m] for m in _PAIRED_METRICS}
    if report.baseline_metrics is not None:
        data["baseline_metrics"] = report.baseline_metrics
    if report.gate_a is not None:
        data["gate_a"] = {
            k: report.gate_a[k] for k in (
                "engineering_passed", "statistically_significant", "checks", "net_wins",
                "hard_oos_new_false_acceptances",
            )
        }
    if report.split == "dev" or reveal_heldout:
        data["details"] = [
            {
                **r.case.model_dump(),
                "returned_sources": list(dict.fromkeys(r.returned_sources)),
                "latency_ms": r.latency_ms, "error": r.error, "degraded": r.degraded,
                "telemetry": r.telemetry,
                "candidates": asdict(r.diagnostics) if r.diagnostics is not None else None,
                "scores": score_record(r),
            }
            for r in report.records
        ]
    return data


def serialize_retrieval_report(report: RetrievalReport, *, reveal_heldout: bool = False) -> str:
    return json.dumps(_report_data(report, reveal_heldout), ensure_ascii=False, indent=2) + "\n"


def format_retrieval_report(report: RetrievalReport, *, reveal_heldout: bool = False) -> str:
    data = _report_data(report, reveal_heldout)
    lines = [f"# LocalHub 规则检索评测 · {report.split}", "", "## 评测配置", "",
             "```json", json.dumps(data["manifest"], ensure_ascii=False, indent=2), "```", "",
             "## 总体及分类指标", ""]
    columns = {"总体": data["metrics"], **data["by_category"]}
    lines.extend(["| 指标 | " + " | ".join(columns) + " |", "|---|" + "---:|" * len(columns)])
    for key in data["metrics"]:
        cells = []
        for metrics in columns.values():
            value = metrics.get(key, "—")
            cells.append(f"{value:.6f}" if isinstance(value, float) else str(value))
        lines.append(f"| {key} | " + " | ".join(cells) + " |")
    if "paired" in data:
        lines.extend(["", "## 配对统计", "", "```json", json.dumps(data["paired"], indent=2), "```"])
    for key, title in (("baseline_metrics", "基线指标"), ("gate_a", "门禁 A")):
        if key in data:
            lines.extend(["", f"## {title}", "", "```json", json.dumps(data[key], indent=2), "```"])
    if "details" in data:
        lines.extend(["", "## 逐题结果"])
        for row in data["details"]:
            lines.extend(["", f"### {row['case_id']}", "", row["query"], "",
                          "```json", json.dumps(row, ensure_ascii=False, indent=2), "```"])
    return "\n".join(lines) + "\n"
