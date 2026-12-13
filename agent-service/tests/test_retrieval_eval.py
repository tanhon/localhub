import asyncio
import json
import unicodedata
from collections import Counter
from contextlib import closing
from dataclasses import replace
from pathlib import Path
from types import SimpleNamespace
from typing import get_args

import pytest
from pydantic import ValidationError
from qdrant_client import QdrantClient, models

from app.rag import RuleSearchUnavailableError, load_rule_chunks
from evals import retrieval_eval
from evals.retrieval_eval import (
    CandidateDiagnostics,
    RetrievalRecord,
    RetrievalReport,
    aggregate_metrics,
    compare_paired_runs,
    evaluate_gate_a,
    exact_mcnemar_p_value,
    format_retrieval_report,
    run_retrieval_cases,
    serialize_retrieval_report,
    verify_qdrant_corpus_consistency,
)
from evals.retrieval_schema import (
    DATASET_FILES,
    Category,
    ConfusionPair,
    RetrievalCase,
    load_retrieval_cases,
    validate_retrieval_dataset,
)
from scripts import run_retrieval_evals as cli


A, B, C, X, Y, Z = [c.source for c in load_rule_chunks()[:6]]


def test_dataset_contract_and_no_overlap_with_existing_turns():
    validate_retrieval_dataset()
    dev, heldout = load_retrieval_cases("dev"), load_retrieval_cases("heldout")
    for split, cases, counts, positives, partials in [
        ("dev", dev, (10, 10, 8, 4, 4, 8), 28, 2),
        ("heldout", heldout, (14, 14, 10, 6, 9, 15), 38, 4),
    ]:
        assert len(cases) == sum(counts)
        assert {c.case_id for c in cases} == {f"ret-{split}-{i:03}" for i in range(1, len(cases) + 1)}
        assert Counter(c.category for c in cases) == dict(zip(get_args(Category), counts, strict=True))
        assert Counter(c.answerability for c in cases) == {
            "full": positives - partials, "partial": partials, "none": len(cases) - positives,
        }
    assert {c.family_id for c in dev}.isdisjoint(c.family_id for c in heldout)
    positive = [c for c in heldout if c.answerability != "none"]
    sources = {s for c in positive for g in c.required_source_groups for s in g}
    assert len(sources) == 17
    assert sources == {chunk.source for chunk in load_rule_chunks()}
    assert {c.confusion_pair for c in positive if c.confusion_pair} == set(get_args(ConfusionPair))

    def normalize(query):
        return "".join(c for c in unicodedata.normalize("NFKC", query).casefold() if c.isalnum())

    old = []
    for split, path in DATASET_FILES.items():
        old.extend(json.loads(path.with_name(f"{split}_cases.json").read_bytes()))
    assert len(old) == 28
    seen = {normalize(turn) for case in old for turn in case["turns"]}
    collisions = []
    for case in dev + heldout:
        key = normalize(case.query)
        if key in seen:
            collisions.append(case.case_id)
        seen.add(key)
    assert collisions == []


def test_dev_reads_only_the_requested_dataset(monkeypatch):
    opened = []
    original = Path.open

    def track(path, *args, **kwargs):
        if path.suffix == ".json":
            opened.append(path.name)
            if "heldout" in path.name:
                pytest.fail("开发集不得打开盲评集")
        return original(path, *args, **kwargs)

    monkeypatch.setattr(Path, "open", track)
    assert len(load_retrieval_cases("dev")) == 44
    assert opened == ["retrieval_dev.json"]


@pytest.mark.parametrize("changes", [
    {"query": " "}, {"query": "问" * 201}, {"query": 2}, {"extra": True},
    {"case_id": "ret-heldout-001"}, {"required_source_groups": [[]]},
    {"required_source_groups": [["unknown"]]}, {"category": "hard_oos"},
    {"answerability": "none"}, {"unsupported_claim": "不应提供"},
    {"answerability": "partial", "category": "multi_clause"},
    {"category": "multi_clause", "required_source_groups": [[A, B], [B, A]]},
    {"category": "multi_clause", "required_source_groups": [[A]]},
])
def test_invalid_case_is_rejected(changes):
    data = load_retrieval_cases("dev")[0].model_dump()
    with pytest.raises(ValidationError):
        RetrievalCase.model_validate({**data, **changes})


def _case(index, groups=None, *, negative=None, family="example", partial=False):
    return RetrievalCase(
        case_id=f"ret-heldout-{index:03}", split="heldout", family_id=family,
        query=f"仅限测试的保密问题{index}", category=negative or ("multi_clause" if groups else "exact_term"),
        answerability="none" if negative else "partial" if partial else "full",
        required_source_groups=[] if negative else groups or [[A]],
        unsupported_claim="保密诉求" if partial else None,
    )


def test_blind_reports_have_only_aggregates_even_with_failures_and_paired_results():
    records = [
        RetrievalRecord(_case(1, [[A]], partial=True), [X], 10),
        RetrievalRecord(_case(2, negative="hard_oos"), [], 12, error=True),
    ]
    manifest = {"git_sha": "abc", "corpus_hash": "def", "dataset_hash": "ghi", "config": {"top_k": 4}}
    paired = compare_paired_runs(records, records)
    report = RetrievalReport("heldout", manifest, records, paired)
    output = serialize_retrieval_report(report)
    data = json.loads(output)
    assert set(data) == {"split", "manifest", "metrics", "by_category", "paired"}
    assert data["manifest"] == manifest
    assert data["paired"]["ties"] == 1
    assert set(data["by_category"]) == set(get_args(Category))
    assert data["by_category"]["hard_oos"]["retrieval_error_rate"] == 1
    for render in (serialize_retrieval_report, format_retrieval_report):
        blind = render(report)
        for forbidden in (
            "query", "case_id", "expected_sources", "required_source_groups", "returned_sources",
            "details", "failures", "scores", "ret-heldout-", "保密", "example", A, X,
        ):
            assert forbidden not in blind
        assert records[0].case.query in render(report, reveal_heldout=True)
        with pytest.raises(ValueError):
            render(replace(report, split="dev"))


def test_three_layers_deduplicate_and_score_groups_and_keep_error_latency(monkeypatch):
    positives = [
        RetrievalRecord(_case(1, [[A, B], [C]]), [X, X, B, Y, C, C], 1, diagnostics=CandidateDiagnostics(
            dense=[B, *map(str, range(7)), C], bm25=[A, C], rrf=[X, C],
        )),
        RetrievalRecord(_case(2, [[A], [C]]), [A, A, X, Y, Z, C], 2, degraded=True,
                        diagnostics=CandidateDiagnostics(dense=[], bm25=[A], rrf=[A, C])),
        RetrievalRecord(_case(3, [[B]], partial=True), [], 3),
    ]
    negatives = [
        RetrievalRecord(_case(4, negative="hard_oos"), [], 4),
        RetrievalRecord(_case(5, negative="hard_oos"), [A], 5),
        RetrievalRecord(_case(6, negative="easy_oos"), [], 6),
    ]

    class Unavailable:
        async def search(self, query, *, top_k):
            raise next(errors)

    errors = iter([RuleSearchUnavailableError(), TimeoutError()])
    clock = iter([0.0, 0.7, 1.0, 1.9])
    monkeypatch.setattr(retrieval_eval, "perf_counter", lambda: next(clock))
    failures = asyncio.run(run_retrieval_cases(
        [_case(7, negative="hard_oos"), _case(8, negative="weak_bait_oos")], Unavailable(),
    ))
    metrics = aggregate_metrics(positives + negatives + failures)
    assert metrics == pytest.approx({
        "count": 8, "positives": 3, "negatives": 5,
        "dense_recall_at_8": 0.25, "bm25_recall_at_8": 0.75, "union_recall": 0.75,
        "rrf_recall_at_8": 0.75, "bm25_unique_hits": 2,
        "hit_at_1": 1 / 3, "recall_at_4": 0.5, "mrr_at_4": 0.5, "all_required_at_4": 1 / 3,
        "returned_precision": (2 / 4 + 2 / 5) / 3, "positive_empty_rate": 1 / 3,
        "oos_rejection_rate": 2 / 5, "hard_oos_rejection_rate": 1 / 3, "false_acceptance_rate": 1 / 5,
        "retrieval_error_rate": 2 / 8, "degradation_rate": 1 / 8,
        "avg_ms": 1621 / 8, "p50_ms": 4, "p95_ms": 900,
    })
    assert "dense_recall_at_8" not in aggregate_metrics(positives[-1:])
    assert aggregate_metrics([replace(positives[0], error=True)])["hit_at_1"] == 0


def test_paired_exact_test_and_cluster_sampling_are_order_independent():
    assert exact_mcnemar_p_value(0, 0) == 1
    assert exact_mcnemar_p_value(3, 0) == 0.25
    assert exact_mcnemar_p_value(0, 6) == exact_mcnemar_p_value(6, 0) == 0.03125
    assert exact_mcnemar_p_value(4, 1) == 0.375
    base = [
        RetrievalRecord(_case(1), [], 1), RetrievalRecord(_case(2), [], 1),
        RetrievalRecord(_case(3, family="other"), [A], 1),
    ]
    candidate = [replace(base[0], returned_sources=[A]), base[1], replace(base[2], returned_sources=[])]
    paired = compare_paired_runs(base, candidate[::-1])
    assert paired == compare_paired_runs(base[::-1], candidate)
    assert (paired["wins"], paired["losses"], paired["ties"]) == (1, 1, 1)
    assert (paired["seed"], paired["bootstrap_samples"], paired["family_count"]) == (42, 2000, 2)
    # 前两题同族，抽到它们时始终一起出现，因此上界为 1/2 而不是 1。
    for metric in ("hit_at_1", "recall_at_4", "mrr_at_4"):
        assert paired["ci_95"][metric] == (-1.0, 0.5)
        assert paired["deltas"][metric] == 0
    for invalid in (candidate[:-1], candidate + [candidate[0]], [base[2], *candidate[1:]]):
        with pytest.raises(ValueError):
            compare_paired_runs(base, invalid)



def test_gate_a_engineering_thresholds_and_significance():
    positives = [
        RetrievalRecord(_case(i, [[A], [B]]), [X, A, B], 1) for i in range(1, 39)
    ]
    negatives = [
        RetrievalRecord(_case(i, negative="hard_oos" if i <= 53 else "easy_oos"), [], 1)
        for i in range(39, 69)
    ]

    def run(wins, *mistakes):
        records = positives + negatives
        for i in range(wins):
            records[i] = replace(records[i], returned_sources=[A, B])
        for i in mistakes:
            records[i] = replace(records[i], returned_sources=[X])
        return records

    base = run(0, 38)
    boundary = run(2, 38)
    gate = evaluate_gate_a(base, boundary)
    assert gate["engineering_passed"] and not gate["statistically_significant"]
    assert gate["net_wins"] == 2
    assert gate["paired"]["deltas"]["hit_at_1"] == pytest.approx(2 / 38)
    assert evaluate_gate_a(base, run(6))["statistically_significant"]
    assert not evaluate_gate_a(base, run(1))["engineering_passed"]
    assert not evaluate_gate_a(run(0), boundary)["checks"]["oos_non_regression"]
    assert not evaluate_gate_a(run(0, 38, 54), run(2, 38, 54))["checks"]["oos_minimum"]
    swapped = evaluate_gate_a(base, run(2, 39))
    assert swapped["hard_oos_new_false_acceptances"] == 1 and not swapped["engineering_passed"]

    missing = run(2)
    missing[0] = replace(missing[0], returned_sources=[A])
    checks = evaluate_gate_a(base, missing)["checks"]
    assert not checks["recall_at_4"] and not checks["all_required_at_4"]
    lower_mrr = run(2)
    for i in range(2, 9):
        lower_mrr[i] = replace(lower_mrr[i], returned_sources=[X, Y, A, B])
    assert not evaluate_gate_a(base, lower_mrr)["checks"]["mrr_at_4"]
    with pytest.raises(ValueError):
        evaluate_gate_a(base[:-1], boundary[:-1])


def _collection(chunks, *, extra=0, drift=False):
    client = QdrantClient(":memory:")
    client.create_collection("rules", vectors_config=models.VectorParams(size=1, distance=models.Distance.COSINE))
    points = [
        models.PointStruct(id=c.point_id, vector=[1.0], payload={"content_hash": c.content_hash})
        for c in chunks
    ]
    if drift:
        points[-1].payload["content_hash"] = "stale"
    points.extend(models.PointStruct(id=i, vector=[1.0], payload={}) for i in range(extra))
    client.upsert("rules", points=points)
    return client


def test_corpus_consistency_scans_all_pages():
    chunks = load_rule_chunks()
    with closing(_collection(chunks)) as client:
        verify_qdrant_corpus_consistency(client, "rules", chunks)
    for message, subset, extra, drift in [
        ("缺少 1", chunks[1:], 0, False),
        ("多余 101", chunks, 101, False),
        ("哈希不符 1", chunks, 0, True),
    ]:
        with closing(_collection(subset, extra=extra, drift=drift)) as client:
            with pytest.raises(ValueError, match=message):
                verify_qdrant_corpus_consistency(client, "rules", chunks)


def test_dense_cli_defaults_preflight_and_offline_reports(tmp_path, monkeypatch, capsys):
    defaults = cli.parse_args([])
    assert (defaults.split, defaults.mode, defaults.top_k) == ("dev", "dense", 4)
    assert defaults.out_dir == cli.SERVICE_DIR.parent / "docs" / "evals"
    assert not defaults.skip_consistency_check
    with pytest.raises(SystemExit):
        cli.parse_args(["--mode", "hybrid"])
    settings = SimpleNamespace(
        qdrant_collection="rules", embedding_model="fake", rule_min_score=0.4,
        llm_timeout_seconds=5, request_timeout_seconds=3,
    )
    monkeypatch.setattr(cli, "Settings", lambda: settings)
    monkeypatch.setattr(cli.subprocess, "check_output", lambda *a, **kw: "abc")
    chunks = load_rule_chunks()
    calls = []

    class OfflineRetriever:
        def __init__(self, config):
            assert config is settings

        async def search(self, query, *, top_k):
            calls.append(top_k)
            return [{"source": A}]

        async def aclose(self):
            calls.append("closed")

    monkeypatch.setattr(cli, "AsyncRulesRetriever", OfflineRetriever)
    args = ["--out-dir", str(tmp_path), "--tag", "offline"]
    monkeypatch.setattr(cli, "create_qdrant_client", lambda _: _collection(chunks[1:]))
    assert cli.main(args) == 1
    assert not calls and not list(tmp_path.iterdir())

    monkeypatch.setattr(cli, "create_qdrant_client", lambda _: _collection(chunks))
    assert cli.main(args) == 0
    assert calls == [4] * 44 + ["closed"]
    dev = json.loads((tmp_path / "retrieval-dev-dense-offline.json").read_bytes())
    assert len(dev["details"]) == 44 and dev["manifest"]["config"]["consistency_checked"]
    assert dev["metrics"]["returned_precision"] > 0

    monkeypatch.setattr(cli, "create_qdrant_client", lambda _: pytest.fail("调试运行不应预检"))
    assert cli.main(args + ["--split", "heldout", "--skip-consistency-check", "--top-k", "3"]) == 0
    assert calls[45:] == [3] * 68 + ["closed"]
    blind = json.loads((tmp_path / "retrieval-heldout-dense-offline.json").read_bytes())
    assert blind["metrics"]["count"] == 68 and "details" not in blind
    assert not blind["manifest"]["config"]["consistency_checked"]
    assert blind["manifest"]["dataset_hash"] != dev["manifest"]["dataset_hash"]
    assert blind["manifest"]["corpus_hash"] == dev["manifest"]["corpus_hash"]
    md = (tmp_path / "retrieval-heldout-dense-offline.md").read_text(encoding="utf-8")
    assert "ret-heldout-" not in md and "ret-heldout-" not in capsys.readouterr().out
