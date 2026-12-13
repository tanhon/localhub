"""独立评测规则检索，不启动 Agent 或调用对话模型。"""

import argparse
import asyncio
import json
import re
import subprocess
import sys
from contextlib import AsyncExitStack, aclosing, closing
from datetime import UTC, datetime
from hashlib import sha256
from pathlib import Path

from pydantic import ValidationError
from pydantic_settings import SettingsError
from qdrant_client.http.exceptions import ResponseHandlingException, UnexpectedResponse

SERVICE_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SERVICE_DIR))

from app.config import Settings
from app.rag import (
    AsyncRulesRetriever, EmbeddingError, HybridRulesRetriever, LocalBM25Index, create_qdrant_client, load_rule_chunks,
)
from evals.retrieval_eval import (
    EXPERIMENTS,
    PRODUCTION_MODES,
    RetrievalReport,
    SharedQueryEmbedder,
    aggregate_metrics,
    compare_paired_runs,
    evaluate_gate_a,
    format_retrieval_report,
    run_ablation_dev,
    run_latency_benchmark,
    run_retrieval_cases,
    serialize_retrieval_report,
    verify_qdrant_corpus_consistency,
)
from evals.retrieval_schema import DATASET_FILES, load_retrieval_cases

OVERRIDES = {"rrf_k": int, "rerank_min_score": float, "bm25_min_score": float, "bm25_min_coverage": float}


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="LocalHub 规则检索评测")
    parser.add_argument("--split", choices=("dev", "heldout"), help="默认 dev，单独运行混合检索请显式指定分集")
    parser.add_argument("--mode", choices=(*PRODUCTION_MODES, *EXPERIMENTS), default="dense")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--ablation-dev", action="store_true", help="按题共享向量，运行 E0–E6")
    group.add_argument("--latency-benchmark", action="store_true", help="预热后串行交错运行两轮")
    group.add_argument("--compare-baseline", choices=PRODUCTION_MODES, help="与指定基线做配对比较")
    parser.add_argument("--dense-unthresholded", action="store_true", help="E5 关闭向量召回阈值")
    for name, kind in OVERRIDES.items():
        parser.add_argument("--" + name.replace("_", "-"), type=kind)
    parser.add_argument("--tag", default=datetime.now(UTC).strftime("%Y%m%dT%H%M%SZ"))
    parser.add_argument("--top-k", type=int, default=4, choices=range(1, 21), metavar="1-20")
    parser.add_argument("--skip-consistency-check", action="store_true", help="仅供调试，跳过 Qdrant 语料核对")
    parser.add_argument("--out-dir", type=Path, default=SERVICE_DIR.parent / "docs" / "evals")
    args = parser.parse_args(argv)
    if args.split is None and args.mode in ("hybrid", "hybrid_rerank") and not args.compare_baseline:
        parser.error("单独运行混合检索请指定 --split dev 或 --split heldout")
    args.split = args.split or "dev"
    args.overrides = {
        "rule_" + key: getattr(args, key) for key in OVERRIDES if getattr(args, key) is not None
    }
    if args.split == "heldout":
        if args.ablation_dev or args.latency_benchmark or args.overrides or args.dense_unthresholded:
            parser.error("盲评禁止调参、批量消融和延迟测试")
        if args.mode in EXPERIMENTS and args.compare_baseline != "dense":
            parser.error("盲评实验仅允许单个冻结候选与 dense 比较")
        if args.compare_baseline:
            if args.mode == "dense":
                args.mode, args.compare_baseline = args.compare_baseline, "dense"
            if args.compare_baseline != "dense" or args.skip_consistency_check:
                parser.error("门禁 A 需要 dense 基线和完整语料校验")
    if args.compare_baseline == args.mode:
        parser.error("候选和基线必须不同")
    if (args.mode in EXPERIMENTS or args.ablation_dev or args.latency_benchmark or args.compare_baseline) and args.top_k != 4:
        parser.error("消融、延迟和配对比较固定使用 Top-4")
    if args.dense_unthresholded and not (args.ablation_dev or args.mode == "e5"):
        parser.error("--dense-unthresholded 仅用于 E5")
    if (args.ablation_dev or args.latency_benchmark) and args.mode != "dense":
        parser.error("批量评测无需指定单一模式")
    if not re.fullmatch(r"[\w.-]+", args.tag):
        parser.error("标签仅支持文字、数字、下划线、点和短横线")
    return args


def _label(args: argparse.Namespace) -> str:
    if args.ablation_dev:
        return "ablation"
    if args.latency_benchmark:
        return "latency"
    return f"{args.mode}-vs-{args.compare_baseline}" if args.compare_baseline else args.mode


async def _run(args: argparse.Namespace) -> RetrievalReport | dict:
    settings = Settings(**args.overrides)
    cases = load_retrieval_cases(args.split)
    chunks = load_rule_chunks()
    check = not args.skip_consistency_check and (
        args.mode not in ("bm25", "e1", "e6") or args.compare_baseline or args.ablation_dev or args.latency_benchmark
    )
    if check:
        with closing(create_qdrant_client(settings)) as client:
            verify_qdrant_corpus_consistency(client, settings.qdrant_collection, chunks)

    corpus = "\n".join(sorted(f"{c.point_id} {c.content_hash}" for c in chunks))
    manifest = {
        "git_sha": subprocess.check_output(
            ["git", "rev-parse", "HEAD"], cwd=SERVICE_DIR, text=True, stderr=subprocess.DEVNULL,
        ).strip(),
        "corpus_hash": sha256(corpus.encode()).hexdigest(),
        "dataset_hash": sha256(DATASET_FILES[args.split].read_bytes()).hexdigest(),
        "config": {
            "mode": _label(args) if args.ablation_dev or args.latency_benchmark else args.mode,
            "tag": args.tag, "top_k": args.top_k, "compare_baseline": args.compare_baseline,
            "min_score": settings.rule_min_score, "embedding_model": settings.embedding_model,
            "collection": settings.qdrant_collection, "consistency_checked": bool(check),
            "dense_unthresholded": args.dense_unthresholded or args.mode == "e2",
            "overrides": args.overrides, "shared_embedding": args.ablation_dev, "concurrency": 1,
            **{
                key.removeprefix("rule_"): getattr(settings, key)
                for key in (
                    "rerank_model", "rule_rrf_k", "rule_bm25_min_score", "rule_bm25_min_coverage",
                    "rule_rerank_min_score", "rule_recall_limit", "rule_rerank_candidate_limit",
                    "rule_retrieval_timeout_seconds", "rule_embedding_timeout_seconds",
                    "rule_qdrant_timeout_seconds", "rule_rerank_timeout_seconds",
                ) if hasattr(settings, key)
            },
        },
    }
    if args.mode in EXPERIMENTS:
        manifest["config"]["experiment"] = {
            **EXPERIMENTS[args.mode], "dense_unthresholded": manifest["config"]["dense_unthresholded"],
        }
    async with AsyncExitStack() as stack:
        dense = None
        if args.ablation_dev:
            embedder = await stack.enter_async_context(SharedQueryEmbedder(settings))
            dense = await stack.enter_async_context(aclosing(AsyncRulesRetriever(settings, embedder=embedder)))
        if _label(args) == "dense":
            searcher = AsyncRulesRetriever(settings)
        else:
            searcher = HybridRulesRetriever(settings, dense=dense, bm25_index=LocalBM25Index.from_chunks(chunks))
        retriever = await stack.enter_async_context(aclosing(searcher))
        if args.ablation_dev:
            runs = await run_ablation_dev(cases, retriever, dense_unthresholded=args.dense_unthresholded)
            manifest["config"]["experiments"] = {
                **EXPERIMENTS, "e5": {**EXPERIMENTS["e5"], "dense_unthresholded": args.dense_unthresholded},
            }
            return {
                "split": "dev", "manifest": manifest,
                "metrics": {name: aggregate_metrics(rows) for name, rows in runs.items()},
                "paired_vs_e0": {
                    name: compare_paired_runs(runs["e0"], rows) for name, rows in runs.items() if name != "e0"
                },
            }
        if args.latency_benchmark:
            return {"split": "dev", "manifest": manifest, **await run_latency_benchmark(cases, retriever)}
        if args.compare_baseline:
            baseline = await run_retrieval_cases(cases, retriever, mode=args.compare_baseline)
        records = await run_retrieval_cases(
            cases, retriever, top_k=args.top_k, mode=args.mode, dense_unthresholded=args.dense_unthresholded,
        )
    if args.compare_baseline:
        gate = evaluate_gate_a(baseline, records) if args.split == "heldout" else None
        paired = gate["paired"] if gate else compare_paired_runs(baseline, records)
        return RetrievalReport(args.split, manifest, records, paired, aggregate_metrics(baseline), gate)
    return RetrievalReport(args.split, manifest, records)


def _batch_markdown(data: dict) -> str:
    def table(rows: dict) -> list[str]:
        columns = list(rows)
        keys = dict.fromkeys(k for row in rows.values() for k in row)
        result = ["| 指标 | " + " | ".join(columns) + " |", "|---|" + "---:|" * len(columns)]
        for key in keys:
            values = [row.get(key, "—") for row in rows.values()]
            result.append(f"| {key} | " + " | ".join(
                f"{v:.6f}" if isinstance(v, float) else str(v) for v in values
            ) + " |")
        return result

    if "metrics" in data:
        lines = ["# 开发集消融对比", "", *table(data["metrics"]), "", "## 与 E0 的配对统计"]
        extra = data["paired_vs_e0"]
    else:
        lines = ["# 开发集交错延迟", "", "## 两轮合计", "", *table(data["combined"])]
        for i, rows in enumerate(data["rounds"], 1):
            lines.extend(["", f"## 第 {i} 轮", "", *table(rows)])
        lines.extend(["", f"两轮重排共消耗 {data['rerank_total_tokens']} 个 Token，"
                      f"含预热合计 {data['rerank_total_tokens_including_warmup']} 个。", "", "## 预热"])
        extra = data["warmup"]
    lines.extend(["", "```json", json.dumps(extra, indent=2), "```", "", "## 评测配置", "",
                  "```json", json.dumps(data["manifest"], ensure_ascii=False, indent=2), "```"])
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    try:
        report = asyncio.run(_run(args))
        args.out_dir.mkdir(parents=True, exist_ok=True)
        name = f"retrieval-{args.split}-{_label(args)}-{args.tag}"
        if isinstance(report, RetrievalReport):
            content, markdown = serialize_retrieval_report(report), format_retrieval_report(report)
            summary = f"共 {len(report.records)} 题，检索错误 {sum(r.error for r in report.records)} 次"
        else:
            content, markdown = json.dumps(report, ensure_ascii=False, indent=2) + "\n", _batch_markdown(report)
            summary = "批量评测已完成"
        (args.out_dir / f"{name}.json").write_text(content, encoding="utf-8")
        (args.out_dir / f"{name}.md").write_text(markdown, encoding="utf-8")
    except (ValidationError, SettingsError):
        print("评测配置无效，请检查本地设置。", file=sys.stderr)
        return 1
    except (EmbeddingError, ResponseHandlingException, UnexpectedResponse, OSError, subprocess.CalledProcessError, ValueError) as exc:
        print(f"评测中止（{type(exc).__name__}）。", file=sys.stderr)
        return 1
    print(f"{args.split} / {_label(args)}，{summary}。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
