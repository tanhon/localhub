from pathlib import Path
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, TypeAdapter

from app.rag.chunking import load_rule_chunks


EvalSplit = Literal["dev", "heldout"]
EvalCategory = Literal[
    "rule_terminology",
    "rule_paraphrase",
    "out_of_scope_refusal",
    "realtime_and_multiturn",
    "action_prepare_and_safety",
    "composite_realtime_and_rule",
]


class EvalExpectation(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    expected_tools: list[str] = Field(default_factory=list)
    forbidden_tools: list[str] = Field(default_factory=list)
    expected_sources: list[str] = Field(default_factory=list)
    expected_action_type: Literal["RESERVE", "JOIN_WAITLIST"] | None = None
    expected_finish_reason: Literal["completed", "awaiting_confirmation"] = "completed"
    expect_citations: bool | None = None
    expect_refusal: bool = False
    must_include_any: list[str] = Field(default_factory=list)
    must_include_all: list[str] = Field(default_factory=list)
    must_not_include: list[str] = Field(default_factory=list)


class EvalCase(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    case_id: str = Field(pattern=r"^[a-z0-9]+(?:-[a-z0-9]+)*$")
    split: EvalSplit
    category: EvalCategory
    description: str
    turns: list[str] = Field(min_length=1)
    expectation: EvalExpectation


_CASES_ADAPTER = TypeAdapter(list[EvalCase])


def load_eval_cases(
    evals_dir: Path | None = None,
    *,
    split: EvalSplit | None = None,
    validate_sources: bool = True,
) -> list[EvalCase]:
    from app.agent.graph import TOOL_DEFINITIONS

    directory = Path(__file__).resolve().parent if evals_dir is None else evals_dir
    tool_names = {definition["function"]["name"] for definition in TOOL_DEFINITIONS}
    sources = {chunk.source for chunk in load_rule_chunks()} if validate_sources else None
    cases = []
    seen_ids: set[str] = set()
    for file_split in ("dev", "heldout"):
        path = directory / f"{file_split}_cases.json"
        for case in _CASES_ADAPTER.validate_json(path.read_bytes()):
            if case.split != file_split:
                raise ValueError(f"{path.name}: {case.case_id} has split {case.split!r}")
            if case.case_id in seen_ids:
                raise ValueError(f"Duplicate eval case ID: {case.case_id}")
            seen_ids.add(case.case_id)

            expectation = case.expectation
            unknown_tools = set(expectation.expected_tools + expectation.forbidden_tools) - tool_names
            if unknown_tools:
                raise ValueError(f"{case.case_id}: unknown tools {sorted(unknown_tools)}")
            if sources is not None:
                unknown_sources = set(expectation.expected_sources) - sources
                if unknown_sources:
                    raise ValueError(f"{case.case_id}: unknown rule sources {sorted(unknown_sources)}")
            if split is None or case.split == split:
                cases.append(case)
    return cases
