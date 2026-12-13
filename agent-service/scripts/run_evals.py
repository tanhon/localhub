import argparse
import asyncio
import json
import subprocess
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Literal

from langchain_openai import ChatOpenAI

SERVICE_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = SERVICE_DIR.parent
if str(SERVICE_DIR) not in sys.path:
    sys.path.insert(0, str(SERVICE_DIR))

from app.config import Settings
from app.rag import HybridRulesRetriever
from evals.runner import CaseExecutionDetail, format_markdown_report, run_eval_suite
from evals.schema import EvalCase, EvalSplit, load_eval_cases


def _git_short_sha() -> str | None:
    try:
        completed = subprocess.run(
            ["git", "rev-parse", "--short", "HEAD"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            timeout=5,
            check=False,
        )
    except OSError:
        return None
    sha = completed.stdout.strip()
    return sha if completed.returncode == 0 and sha else None


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="运行 LocalHub Agent 固定评测集并产出基线报告。")
    parser.add_argument(
        "--split",
        choices=("all", "dev", "heldout"),
        default="all",
        help="选择运行的评测切分（默认 all）",
    )
    parser.add_argument(
        "--case",
        action="append",
        dest="case_ids",
        default=None,
        help="仅运行指定 case_id（可重复传入，例如 --case dev-01 --case dev-08）",
    )
    parser.add_argument(
        "--temperature",
        type=float,
        default=None,
        help="可选：覆盖默认温度；不传则严格沿用线上 ChatOpenAI 默认配置",
    )
    parser.add_argument(
        "--concurrency",
        type=int,
        default=2,
        help="同时执行的评测题数（默认 2，控制限流风险）",
    )
    parser.add_argument(
        "--tag",
        default="day11-baseline",
        help="报告标签（用于文件名和标题，默认 day11-baseline）",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=REPO_ROOT / "docs" / "evals",
        help="报告输出目录（默认 docs/evals）",
    )
    parser.add_argument(
        "--reveal-heldout",
        action="store_true",
        help="是否在终端和 Markdown 报告中展开 heldout 错题详情（默认隐藏，防调优过拟合）",
    )
    return parser.parse_args(argv)


def select_cases(split: Literal["all", "dev", "heldout"], case_ids: list[str] | None) -> list[EvalCase]:
    split_arg: EvalSplit | None = None if split == "all" else split
    cases = load_eval_cases(split=split_arg)
    if not case_ids:
        return cases
    wanted = set(case_ids)
    selected = [case for case in cases if case.case_id in wanted]
    missing = sorted(wanted - {case.case_id for case in selected})
    if missing:
        raise SystemExit(f"未找到指定评测题：{', '.join(missing)}")
    return selected


def _build_chat_model_factory(settings: Settings, temperature: float | None):
    if temperature is None:
        return None
    if not settings.dashscope_base_url or not settings.dashscope_api_key:
        raise SystemExit("缺少 DASHSCOPE_BASE_URL 或 DASHSCOPE_API_KEY，无法运行真实模型评测。")

    def _factory() -> ChatOpenAI:
        return ChatOpenAI(
            model=settings.llm_model,
            base_url=str(settings.dashscope_base_url),
            api_key=settings.dashscope_api_key,
            timeout=settings.llm_timeout_seconds,
            max_retries=0,
            temperature=temperature,
        )

    return _factory


async def _run_async(args: argparse.Namespace) -> int:
    settings = Settings()
    if not settings.dashscope_base_url or not settings.dashscope_api_key:
        raise SystemExit("缺少 DASHSCOPE_BASE_URL 或 DASHSCOPE_API_KEY，请先检查 agent-service/.env。")

    cases = select_cases(args.split, args.case_ids)
    retriever = HybridRulesRetriever(settings)

    def _on_progress(done: int, total: int, detail: CaseExecutionDetail) -> None:
        if detail.case.split == "heldout" and not args.reveal_heldout:
            print(f"[{done:02d}/{total:02d}] heldout 题目已完成（盲评模式，详情已隐藏）", flush=True)
            return
        status = "PASS" if detail.score.passed else f"FAIL ({', '.join(detail.score.failures)})"
        print(
            f"[{done:02d}/{total:02d}] {detail.case.case_id} [{detail.case.category}] -> {status} ({detail.record.elapsed_ms:.0f} ms)",
            flush=True,
        )

    try:
        report = await run_eval_suite(
            cases,
            settings=settings,
            rule_searcher=retriever,
            tag=args.tag,
            git_sha=_git_short_sha(),
            temperature=args.temperature,
            concurrency=args.concurrency,
            split_filter=args.split if not args.case_ids else f"custom({','.join(args.case_ids)})",
            chat_model_factory=_build_chat_model_factory(settings, args.temperature),
            on_case_complete=_on_progress,
        )
    finally:
        await retriever.aclose()

    args.output_dir.mkdir(parents=True, exist_ok=True)
    stamp = datetime.now(timezone(timedelta(hours=8))).strftime("%Y%m%d-%H%M%S")
    stem = f"{args.tag}-{stamp}"
    json_path = args.output_dir / f"{stem}.json"
    md_path = args.output_dir / f"{stem}.md"

    json_path.write_text(
        json.dumps(report.to_json_dict(), ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    markdown = format_markdown_report(report, reveal_heldout=args.reveal_heldout)
    md_path.write_text(markdown, encoding="utf-8")

    s = report.summary
    print("\n=== 评测汇总 ===")
    print(f"总通过率: {s.passed}/{s.total} ({s.pass_rate:.1%})")
    for split_name, stats in s.by_split.items():
        print(f"  - {split_name}: {stats['passed']}/{stats['total']} ({stats['pass_rate']:.1%})")
    print(
        f"工具准确率: {s.tool_accuracy:.1%} | 引用准确率: {s.citation_accuracy:.1%} | 拒答准确率: {s.refusal_accuracy:.1%}"
    )
    print(
        f"平均耗时: {s.avg_elapsed_ms:.0f} ms | Token: in={s.total_prompt_tokens}, out={s.total_completion_tokens}"
    )
    print(f"JSON 报告: {json_path}")
    print(f"Markdown 报告: {md_path}")
    return 0


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    return asyncio.run(_run_async(args))


if __name__ == "__main__":
    raise SystemExit(main())
