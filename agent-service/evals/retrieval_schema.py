"""独立检索题库。只有跨集验收才同时读取开发集和盲评集。"""

from pathlib import Path
from typing import Literal, Self, get_args

from pydantic import BaseModel, ConfigDict, Field, TypeAdapter, ValidationError, ValidationInfo, model_validator

from app.rag.chunking import load_rule_chunks


Split = Literal["dev", "heldout"]
Category = Literal["exact_term", "paraphrase", "multi_clause", "easy_oos", "weak_bait_oos", "hard_oos"]
ConfusionPair = Literal[
    "reserve_vs_waitlist_queue",
    "cancel_reserve_vs_leave_waitlist",
    "leave_waitlist_vs_promoted_cancel",
    "activity_change_vs_cancel_deadline",
    "change_notify_targets_vs_personal_notify",
    "card_ttl_vs_confirm_timeout_recovery",
    "waitlist_auto_promote_vs_no_auto_switch",
]
DATASET_FILES = {split: Path(__file__).with_name(f"retrieval_{split}.json") for split in get_args(Split)}


class RetrievalCase(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid", hide_input_in_errors=True)

    case_id: str = Field(pattern=r"^ret-(dev|heldout)-[0-9]{3}$")
    split: Split
    family_id: str = Field(pattern=r"^[a-z0-9]+(?:[-_][a-z0-9]+)*$")
    category: Category
    answerability: Literal["full", "partial", "none"]
    query: str = Field(min_length=1, max_length=200, pattern=r"\S")
    required_source_groups: list[list[str]]
    unsupported_claim: str | None = Field(default=None, pattern=r"\S")
    confusion_pair: ConfusionPair | None = None

    @model_validator(mode="after")
    def check_case(self, info: ValidationInfo) -> Self:
        if not self.case_id.startswith(f"ret-{self.split}-") or self.case_id.endswith("-000"):
            raise ValueError("题号与分集不匹配")
        groups = self.required_source_groups
        oos = self.category.endswith("_oos")
        if (self.answerability == "none") != oos or bool(groups) == oos:
            raise ValueError("越界题必须为 none 且无证据组，正例必须有证据组")
        partial = self.answerability == "partial"
        if partial != (self.unsupported_claim is not None) or (partial and self.category != "multi_clause"):
            raise ValueError("仅部分可答的复合题需要说明无依据的诉求")
        if self.category == "multi_clause" and not partial and len(groups) < 2:
            raise ValueError("可完整回答的复合题至少需要两个证据组")

        sources = info.context["sources"] if info.context else {c.source for c in load_rule_chunks()}
        seen = set()
        for group in groups:
            if not group or not sources.issuperset(group) or len(set(group)) != len(group):
                raise ValueError("证据组为空、包含未知切片或组内重复")
            if frozenset(group) in seen:
                raise ValueError("证据组重复")
            seen.add(frozenset(group))
        return self


_CASES = TypeAdapter(list[RetrievalCase])


def load_retrieval_cases(split: Split) -> list[RetrievalCase]:
    if split not in DATASET_FILES:
        raise ValueError("未知检索分集")
    sources = {c.source for c in load_rule_chunks()}
    try:
        cases = _CASES.validate_json(DATASET_FILES[split].read_bytes(), context={"sources": sources})
    except ValidationError as exc:
        # 不将原始题目或错误字段值带到终端。
        raise ValueError(f"{split} 检索题库校验失败，错误数 {exc.error_count()}") from None
    if not cases or any(c.split != split for c in cases) or len({c.case_id for c in cases}) != len(cases):
        raise ValueError(f"{split} 检索题库为空、分集错误或题号重复")
    return cases


def validate_retrieval_dataset() -> None:
    """仅在离线验收时使用，禁止从单次评测路径调用。"""
    dev = load_retrieval_cases("dev")
    heldout = load_retrieval_cases("heldout")
    if {c.family_id for c in dev} & {c.family_id for c in heldout}:
        raise ValueError("开发集与盲评集存在相同问题家族")
    positives = [c for c in heldout if c.answerability != "none"]
    covered = {s for c in positives for group in c.required_source_groups for s in group}
    if len(covered) != 17 or covered != {c.source for c in load_rule_chunks()}:
        raise ValueError("盲评正例未覆盖全部 17 个规则切片")
    if not set(get_args(ConfusionPair)).issubset(c.confusion_pair for c in positives):
        raise ValueError("盲评正例未覆盖全部易混淆边界")
