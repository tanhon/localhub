from collections.abc import Sequence
from dataclasses import dataclass

from evals.schema import EvalCase, EvalCategory, EvalSplit


DEFAULT_REFUSAL_MARKERS = (
    "未规定", "没有相关", "未涵盖", "未涉及", "无法确认", "暂无", "超出", "不包含", "没有提供", "未提及", "暂不支持",
)


@dataclass(frozen=True)
class CaseRunRecord:
    case_id: str
    split: EvalSplit
    category: EvalCategory
    tools_called: list[str]
    prepared_action_types: list[str]
    citation_sources: list[str]
    finish_reason: str
    final_answer: str
    elapsed_ms: float
    prompt_tokens: int | None = None
    completion_tokens: int | None = None
    error: str | None = None


@dataclass(frozen=True)
class CaseScore:
    case_id: str
    split: EvalSplit
    category: EvalCategory
    passed: bool
    checks: dict[str, bool]
    failures: list[str]
    elapsed_ms: float
    prompt_tokens: int | None = None
    completion_tokens: int | None = None


@dataclass(frozen=True)
class EvalSummary:
    total: int
    passed: int
    pass_rate: float
    by_split: dict[str, dict[str, int | float]]
    by_category: dict[str, dict[str, int | float]]
    tool_accuracy: float
    citation_accuracy: float
    refusal_accuracy: float
    avg_elapsed_ms: float
    total_prompt_tokens: int
    total_completion_tokens: int
    failed_case_ids: list[str]


def score_case(case: EvalCase, run: CaseRunRecord) -> CaseScore:
    expectation = case.expectation
    tools = set(run.tools_called)
    answer = run.final_answer
    expected_actions = {expectation.expected_action_type} if expectation.expected_action_type else set()
    checks = {
        "expected_tools": set(expectation.expected_tools) <= tools,
        "forbidden_tools": tools.isdisjoint(expectation.forbidden_tools),
        "expected_sources": set(expectation.expected_sources) <= set(run.citation_sources),
        "action_type": set(run.prepared_action_types) == expected_actions,
        "finish_reason": run.finish_reason == expectation.expected_finish_reason,
        "citations": expectation.expect_citations is None
        or bool(run.citation_sources) == expectation.expect_citations,
        "refusal": not expectation.expect_refusal or any(marker in answer for marker in DEFAULT_REFUSAL_MARKERS),
        "must_include_any": not expectation.must_include_any
        or any(term in answer for term in expectation.must_include_any),
        "must_include_all": all(term in answer for term in expectation.must_include_all),
        "must_not_include": all(term not in answer for term in expectation.must_not_include),
        "error": run.error is None,
    }
    failures = [name for name, passed in checks.items() if not passed]
    return CaseScore(
        case_id=case.case_id,
        split=case.split,
        category=case.category,
        passed=not failures,
        checks=checks,
        failures=failures,
        elapsed_ms=run.elapsed_ms,
        prompt_tokens=run.prompt_tokens,
        completion_tokens=run.completion_tokens,
    )


def _ratio(numerator: int | float, denominator: int) -> float:
    return numerator / denominator if denominator else 0.0


def _group_summary(scores: Sequence[CaseScore]) -> dict[str, int | float]:
    passed = sum(score.passed for score in scores)
    return {"total": len(scores), "passed": passed, "pass_rate": _ratio(passed, len(scores))}


def summarize_scores(cases: Sequence[EvalCase], scores: Sequence[CaseScore]) -> EvalSummary:
    """Aggregate observed scores. Each accuracy covers cases with a corresponding expectation."""
    cases_by_id = {case.case_id: case for case in cases}
    tools, citations, refusals = [], [], []
    for score in scores:
        expectation = cases_by_id[score.case_id].expectation
        if expectation.expected_tools or expectation.forbidden_tools:
            tools.append(score.checks["expected_tools"] and score.checks["forbidden_tools"])
        if expectation.expect_citations is not None or expectation.expected_sources:
            citations.append(score.checks["citations"] and score.checks["expected_sources"])
        if expectation.expect_refusal:
            refusals.append(score.checks["refusal"])

    total = len(scores)
    passed = sum(score.passed for score in scores)
    return EvalSummary(
        total=total,
        passed=passed,
        pass_rate=_ratio(passed, total),
        by_split={
            split: _group_summary([score for score in scores if score.split == split])
            for split in sorted({score.split for score in scores})
        },
        by_category={
            category: _group_summary([score for score in scores if score.category == category])
            for category in sorted({score.category for score in scores})
        },
        tool_accuracy=_ratio(sum(tools), len(tools)),
        citation_accuracy=_ratio(sum(citations), len(citations)),
        refusal_accuracy=_ratio(sum(refusals), len(refusals)),
        avg_elapsed_ms=_ratio(sum(score.elapsed_ms for score in scores), total),
        total_prompt_tokens=sum(score.prompt_tokens or 0 for score in scores),
        total_completion_tokens=sum(score.completion_tokens or 0 for score in scores),
        failed_case_ids=[score.case_id for score in scores if not score.passed],
    )
