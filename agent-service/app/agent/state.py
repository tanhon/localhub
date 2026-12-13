from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Annotated, Literal, NotRequired, TypedDict

from langchain_core.messages import AnyMessage
from langgraph.graph.message import add_messages

from app.agent.trace import TraceCollector
from app.clients.localhub import LocalHubClient
from app.rag import RuleSearcher
from app.rag.snapshot import RuleSnapshotPin

# 上次展示的活动候选
class CandidateActivity(TypedDict):
    position: int
    activityId: str
    title: str
    venueName: str | None
    city: str | None
    district: str | None
    nextSessionStartTime: str | None

# 上次展示的场次候选
class CandidateSession(TypedDict):
    position: int
    activityId: str
    activityTitle: str
    sessionId: str
    startsAt: str
    endsAt: str
    remainingCapacity: int | None

# 发给浏览器SSE的前端活动卡片
class ActivityCard(TypedDict):
    activityId: str
    sessionId: str
    title: str
    startsAt: str
    endsAt: str
    remainingCapacity: int | None

# 对规则文档的引用结构
class Citation(TypedDict):
    citationId: str
    title: str
    source: str
    excerpt: str


# 待确认卡片
class ConfirmationCard(TypedDict):
    actionId: str
    actionType: Literal["RESERVE", "JOIN_WAITLIST", "CANCEL_RESERVATION", "CANCEL_WAITLIST"]
    sessionId: str
    activityTitle: str
    startsAt: str
    endsAt: str
    expiresAt: str
    summary: str


class RecentActionSummary(TypedDict):
    actionTypeLabel: str
    statusLabel: str
    sessionId: str
    recordId: NotRequired[str]


Stage = Literal["working", "reading", "preparing"]

# 本次Graph运行的临时上下文
@dataclass(frozen=True)
class AgentRuntimeContext:
    # 由接口传入，仅供本次图执行，凭据不会进入图状态和模型输入
    localhub_client: LocalHubClient
    access_token: str = field(repr=False)
    conversation_id: str
    emit_status: Callable[[Stage, str], None] | None = None
    emit_cards: Callable[[list[ActivityCard]], None] | None = None
    emit_confirmation_card: Callable[[ConfirmationCard], None] | None = None
    rule_searcher: RuleSearcher | None = None
    rule_min_score: float = 0.45
    rule_top_k: int = 4
    emit_citations: Callable[[list[Citation]], None] | None = None
    trace_collector: TraceCollector | None = None
    recent_actions: tuple[RecentActionSummary, ...] = ()
    recent_actions_incomplete: bool = False
    rule_snapshot_pin: RuleSnapshotPin = field(default_factory=RuleSnapshotPin, repr=False, compare=False)

# 包含需要追踪的信息，所有的节点都能读取和更新这个中心状态
class AgentState(TypedDict):
    # 节点只交回新增消息，add_messages 负责按消息 ID 合并，新信息增加，旧消息替换
    messages: Annotated[list[AnyMessage], add_messages]
    candidate_activities: list[CandidateActivity]
    candidate_sessions: list[CandidateSession]
    tool_rounds: int
    rule_turn_budget_remaining: float
    tool_arg_error_counts: dict[str, int]
    tool_retry_exhausted: bool
    degraded_reason: str | None
    turn_has_tool_success: bool
    turn_rule_search_called: bool
    turn_rule_grounding_retried: bool
    turn_activity_cards: list[ActivityCard]
    turn_citations: list[Citation]
    turn_confirmation_card: ConfirmationCard | None
    turn_verified_reservations: list[dict[str, str]]
    turn_verified_waitlists: list[dict[str, str]]
    final_answer: str
    finish_reason: Literal["completed", "awaiting_confirmation"]
