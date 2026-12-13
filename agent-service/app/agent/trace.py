from datetime import UTC, datetime
from time import perf_counter
from typing import Any, Literal, NotRequired, TypedDict, get_args
from uuid import UUID

from langchain_core.messages import AIMessage

from app.config import RetrievalMode
from app.rag.retrieval import RetrievalTrace


ErrorCategory = Literal[
    "NONE",
    "ARG_ERROR", # 参数自纠错耗尽
    "RETRIEVAL_ERROR", # 规则库不可用
    "BUSINESS_REJECTED", 
    "MODEL_ERROR",
    "UPSTREAM_ERROR", # 401/5xx
]
TurnStatus = Literal["completed", "awaiting_confirmation", "error"]
UNKNOWN_TOOL_LABEL = "__unknown_tool__"

KNOWN_TOOL_NAMES = frozenset({
    "list_categories",
    "search_activities",
    "get_activity_detail",
    "list_my_reservations",
    "list_my_waitlists",
    "list_my_notifications",
    "prepare_action",
    "get_action_status",
    "search_rules",
})

_SAFE_ENUM_VALUES: dict[str, frozenset[str]] = {
    "action_type": frozenset({"RESERVE", "JOIN_WAITLIST", "CANCEL_RESERVATION", "CANCEL_WAITLIST"}),
    "status": frozenset({
        "CONFIRMED", "CANCELLED", "COMPLETED",
        "WAITING", "SUCCESS", "FAILED", "EXPIRED",
    }),
}
_SAFE_INT_FIELDS = frozenset({
    "category_id", "activity_id", "session_id", "target_id", "page_num", "page_size", "top_k", "is_read",
})
_SAFE_BOOL_FIELDS: frozenset[str] = frozenset()
_SAFE_DATE_FIELDS = frozenset({"begin_date", "end_date"})
_REDACTED_TEXT_FIELDS = frozenset({"keyword", "city", "district", "query"})
_SAFE_UUID_FIELDS = frozenset({"action_id"})


class TokenUsage(TypedDict):
    inputTokens: int | None
    outputTokens: int | None
    totalTokens: int | None
    source: Literal["provider", "unavailable"]


class NodeTrace(TypedDict):
    name: str
    durationMs: int
    status: Literal["ok", "degraded", "error"]


class ToolTrace(TypedDict):
    name: str
    durationMs: int
    status: Literal["success", "error"]
    errorCode: str | None
    isRetry: bool
    sanitizedArgs: dict[str, Any]
    retrieval: NotRequired[RetrievalTrace]


# 整轮请求最终产出的顶层快照
class TurnTrace(TypedDict):
    requestId: str
    conversationId: str
    messageId: str | None
    userMessageId: str | None
    createdAt: str
    status: TurnStatus
    degraded: bool
    errorCategory: ErrorCategory
    errorCode: str | None
    totalDurationMs: int
    modelAttempts: int
    modelRetries: int
    selfCorrections: int
    nodes: list[NodeTrace]
    tools: list[ToolTrace]
    citationIds: list[str]
    tokenUsage: TokenUsage


def _non_neg_int(value: Any) -> int | None:
    if isinstance(value, int) and not isinstance(value, bool) and value >= 0:
        return value
    return None


_RETRIEVAL_PATHS = {
    *get_args(RetrievalMode), "unavailable", "bm25_degraded", "bm25_rerank_degraded",
    "dense_degraded", "dense_rerank_degraded", "dense_fallback",
}
_RETRIEVAL_REASONS = {
    "RULE_SNAPSHOT_UNAVAILABLE",
    "EMBEDDING_NOT_CONFIGURED", "EMBEDDING_TIMEOUT", "EMBEDDING_RATE_LIMITED", "EMBEDDING_AUTH_ERROR",
    "EMBEDDING_INVALID_RESPONSE", "EMBEDDING_UPSTREAM_ERROR", "QDRANT_TIMEOUT", "QDRANT_UPSTREAM_ERROR",
    "QDRANT_INVALID_RESPONSE", "BM25_INDEX_UNAVAILABLE", "CORPUS_VERSION_MISMATCH",
    "RERANK_NOT_CONFIGURED", "RERANK_TIMEOUT", "RERANK_RATE_LIMITED", "RERANK_AUTH_ERROR",
    "RERANK_INPUT_ERROR", "RERANK_UPSTREAM_ERROR", "RERANK_INVALID_RESPONSE", "RETRIEVAL_BUDGET_EXHAUSTED",
}


def sanitize_retrieval(value: Any) -> RetrievalTrace | None:
    if not isinstance(value, dict):
        return None
    reasons = value.get("fallbackReasons")
    if (
        value.get("requestedMode") not in get_args(RetrievalMode)
        or not isinstance(value.get("actualPath"), str) or value["actualPath"] not in _RETRIEVAL_PATHS
        or value.get("rerankStatus") not in ("ok", "failed", "skipped", "not_enabled")
        or value.get("outcome") not in ("matched", "no_evidence", "unavailable")
        or type(value.get("degraded")) is not bool or not isinstance(reasons, list)
        or _non_neg_int(value.get("returnedCount")) is None
    ):
        return None
    return RetrievalTrace(
        snapshotRevision=_non_neg_int(value.get("snapshotRevision")),
        requestedMode=value["requestedMode"], actualPath=value["actualPath"], degraded=value["degraded"],
        fallbackReasons=[r for r in reasons if isinstance(r, str) and r in _RETRIEVAL_REASONS],
        rerankStatus=value["rerankStatus"], outcome=value["outcome"], returnedCount=value["returnedCount"],
        embeddingMs=_non_neg_int(value.get("embeddingMs")), qdrantMs=_non_neg_int(value.get("qdrantMs")),
        bm25Ms=_non_neg_int(value.get("bm25Ms")), rerankMs=_non_neg_int(value.get("rerankMs")),
        denseCount=_non_neg_int(value.get("denseCount")), bm25Count=_non_neg_int(value.get("bm25Count")),
        unionCount=_non_neg_int(value.get("unionCount")), rerankInputCount=_non_neg_int(value.get("rerankInputCount")),
        rerankTotalTokens=_non_neg_int(value.get("rerankTotalTokens")),
    )


def _is_iso_date(value: Any) -> bool:
    if not isinstance(value, str) or len(value) != 10:
        return False
    try:
        datetime.strptime(value, "%Y-%m-%d")
        return True
    except ValueError:
        return False


def _canonical_uuid(value: Any) -> str | None:
    if not isinstance(value, str) or len(value) > 64:
        return None
    try:
        return str(UUID(value.strip()))
    except ValueError:
        return None


# 校验工具名
def sanitize_tool_name(name: Any) -> str:
    if isinstance(name, str) and name in KNOWN_TOOL_NAMES:
        return name
    return UNKNOWN_TOOL_LABEL


# 校验工具参数
def sanitize_tool_args(name: Any, args: Any) -> dict[str, Any]:
    if sanitize_tool_name(name) == UNKNOWN_TOOL_LABEL:
        return {"redacted": True}
    if not isinstance(args, dict):
        return {"invalidType": type(args).__name__}

    cleaned: dict[str, Any] = {}
    extra_keys = 0
    for key, value in args.items():
        if key in _SAFE_INT_FIELDS:
            cleaned[key] = value if _non_neg_int(value) is not None else "[invalid]"
        elif key in _SAFE_BOOL_FIELDS:
            cleaned[key] = value if isinstance(value, bool) else "[invalid]"
        elif key in _SAFE_DATE_FIELDS:
            cleaned[key] = value if _is_iso_date(value) else "[invalid]"
        elif key in _SAFE_ENUM_VALUES:
            cleaned[key] = value if isinstance(value, str) and value in _SAFE_ENUM_VALUES[key] else "[invalid]"
        elif key in _SAFE_UUID_FIELDS:
            cleaned[key] = _canonical_uuid(value) or "[invalid]"
        elif key in _REDACTED_TEXT_FIELDS:
            cleaned[key] = {"redacted": True, "length": len(value)} if isinstance(value, str) else "[invalid]"
        else:
            extra_keys += 1
    if extra_keys:
        cleaned["_extraKeysCount"] = extra_keys
    return cleaned


# 提取token用量，不同供应商设置的属性名称可能不一样，优先读LangChain标准化属性
def extract_reply_token_usage(reply: AIMessage) -> tuple[int, int, int] | None:
    usage = getattr(reply, "usage_metadata", None)
    if isinstance(usage, dict):
        inp = _non_neg_int(usage.get("input_tokens"))
        out = _non_neg_int(usage.get("output_tokens"))
        tot = _non_neg_int(usage.get("total_tokens"))
        if inp is not None or out is not None or tot is not None:
            i_val = inp or 0
            o_val = out or 0
            return i_val, o_val, tot if tot is not None else (i_val + o_val)

    resp_meta = getattr(reply, "response_metadata", None)
    if isinstance(resp_meta, dict):
        raw = resp_meta.get("token_usage") or resp_meta.get("usage")
        if isinstance(raw, dict):
            inp = _non_neg_int(raw.get("prompt_tokens") if "prompt_tokens" in raw else raw.get("input_tokens"))
            out = _non_neg_int(raw.get("completion_tokens") if "completion_tokens" in raw else raw.get("output_tokens"))
            tot = _non_neg_int(raw.get("total_tokens"))
            if inp is not None or out is not None or tot is not None:
                i_val = inp or 0
                o_val = out or 0
                return i_val, o_val, tot if tot is not None else (i_val + o_val)
    return None


# 每步追踪的集合
class TraceCollector:
    def __init__(self, request_id: str, conversation_id: str, user_message_id: str | None = None) -> None:
        self.request_id = request_id
        self.conversation_id = conversation_id
        self.user_message_id = user_message_id
        self._started_at = perf_counter()
        self.nodes: list[NodeTrace] = []
        self.tools: list[ToolTrace] = []
        self.model_attempts = 0
        self.model_retries = 0
        self.self_corrections = 0
        self._input_tokens = 0
        self._output_tokens = 0
        self._total_tokens = 0
        self._has_provider_usage = False
        self.citation_ids: list[str] = []

    def record_node(self, name: str, started_at: float, status: Literal["ok", "degraded", "error"] = "ok") -> None:
        self.nodes.append(
            NodeTrace(name=name, durationMs=max(0, int((perf_counter() - started_at) * 1000)), status=status)
        )

    def record_model_attempt(self, *, is_retry: bool = False) -> None:
        self.model_attempts += 1
        if is_retry:
            self.model_retries += 1

    def record_token_usage(self, reply: AIMessage) -> None:
        extracted = extract_reply_token_usage(reply)
        if extracted is None:
            return
        self._has_provider_usage = True # 累计 token 总量
        self._input_tokens += extracted[0]
        self._output_tokens += extracted[1]
        self._total_tokens += extracted[2]

    def record_tool(
        self,
        name: Any,
        args: Any,
        started_at: float,
        *,
        status: Literal["success", "error"],
        error_code: str | None = None,
        is_retry: bool = False,
        retrieval: RetrievalTrace | None = None,
    ) -> None:
        self.tools.append(
            ToolTrace(
                name=sanitize_tool_name(name),
                durationMs=max(0, int((perf_counter() - started_at) * 1000)),
                status=status,
                errorCode=error_code,
                isRetry=is_retry,
                sanitizedArgs=sanitize_tool_args(name, args),
            )
        )
        if name == "search_rules" and (safe := sanitize_retrieval(retrieval)) is not None:
            self.tools[-1]["retrieval"] = safe

    # 按命中顺序去重保存规则引用ID
    def set_citation_ids(self, citation_ids: list[str]) -> None:
        seen: set[str] = set()
        ordered: list[str] = []
        for cid in citation_ids:
            if cid not in seen:
                seen.add(cid)
                ordered.append(cid)
        self.citation_ids = ordered

    def build(
        self,
        *,
        message_id: str | None,
        status: TurnStatus,
        degraded: bool,
        error_category: ErrorCategory,
        error_code: str | None = None,
    ) -> TurnTrace:
        usage = (
            TokenUsage(
                inputTokens=self._input_tokens,
                outputTokens=self._output_tokens,
                totalTokens=self._total_tokens,
                source="provider",
            )
            if self._has_provider_usage
            else TokenUsage(inputTokens=None, outputTokens=None, totalTokens=None, source="unavailable")
        )
        return TurnTrace(
            requestId=self.request_id,
            conversationId=self.conversation_id,
            messageId=message_id,
            userMessageId=self.user_message_id,
            createdAt=datetime.now(UTC).isoformat(timespec="microseconds"),
            status=status,
            degraded=degraded,
            errorCategory=error_category,
            errorCode=error_code,
            totalDurationMs=max(0, int((perf_counter() - self._started_at) * 1000)),
            modelAttempts=self.model_attempts,
            modelRetries=self.model_retries,
            selfCorrections=self.self_corrections,
            nodes=list(self.nodes),
            tools=list(self.tools),
            citationIds=list(self.citation_ids),
            tokenUsage=usage,
        )


_BUSINESS_REJECT_CODES = frozenset({
    "ACTION_PREPARE_REJECTED",
    "ACTIVITY_NOT_FOUND",
    "ACTION_NOT_FOUND",
    "CONFIRMATION_ALREADY_PREPARED",
})


# 最终错误归因
def resolve_turn_error_category(
    result: dict[str, Any],
    collector: TraceCollector,
) -> tuple[ErrorCategory, str | None, bool]:
    degraded_reason = result.get("degraded_reason")
    if isinstance(degraded_reason, str) and degraded_reason:
        return "MODEL_ERROR", degraded_reason, True # 模型降级

    if result.get("tool_retry_exhausted"):
        last_arg_code = next(
            (t["errorCode"] for t in reversed(collector.tools) if t["status"] == "error" and t["errorCode"]),
            "INVALID_TOOL_ARGUMENTS",
        )
        return "ARG_ERROR", last_arg_code, False # 参数纠错次数耗尽

    rule_calls = [t for t in collector.tools if t["name"] == "search_rules"]
    if (
        rule_calls
        and all(t["errorCode"] == "RULES_UNAVAILABLE" for t in rule_calls)
        and not any(t["name"] != "search_rules" and t["status"] == "success" for t in collector.tools)
    ):
        return "RETRIEVAL_ERROR", "RULES_UNAVAILABLE", True # 纯规则检索故障

    if result.get("turn_confirmation_card") is None:
        business_errors = [
            t["errorCode"]
            for t in reversed(collector.tools)
            if t["status"] == "error" and t["errorCode"] in _BUSINESS_REJECT_CODES
        ]
        if business_errors and not any(t["name"] == "prepare_action" and t["status"] == "success" for t in collector.tools):
            return "BUSINESS_REJECTED", business_errors[0], False # 业务逻辑问题

    return "NONE", None, False

