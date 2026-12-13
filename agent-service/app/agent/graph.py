import asyncio
import json
import logging
import re
from datetime import UTC, datetime
from time import perf_counter
from typing import Any, Literal, Protocol
from uuid import uuid4

import httpx
from langchain_core.messages import AIMessage, AnyMessage, HumanMessage, ToolMessage
from langchain_core.runnables import Runnable, RunnableConfig
from langchain_openai import ChatOpenAI
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver
from langgraph.graph import END, START, StateGraph
from langgraph.graph.state import CompiledStateGraph
from openai import APIConnectionError, APIStatusError, APITimeoutError, RateLimitError

from app.agent.output_guard import sanitize_user_facing_answer
from app.agent.prompts import SHANGHAI_TIMEZONE, build_recent_actions_anchor, build_system_message
from app.agent.state import ActivityCard, AgentRuntimeContext, AgentState, Citation, ConfirmationCard
from app.agent.trace import TraceCollector, sanitize_retrieval, sanitize_tool_name
from app.clients.localhub import LocalHubApiError
from app.config import Settings
from app.tools.action_tools import ACTION_TOOL_DEFINITIONS, ACTION_TOOLS, execute_action_tool
from app.tools.read_tools import TOOL_DEFINITIONS as READ_TOOL_DEFINITIONS
from app.tools.read_tools import execute_read_tool
from app.tools.rule_tools import RULE_TOOL_DEFINITIONS, RULE_TOOLS, execute_rule_tool_with_trace


logger = logging.getLogger(__name__)
MAX_TOOL_ROUNDS = 4
MAX_TOOL_CALLS_PER_ROUND = 10
MODEL_MESSAGE_LIMIT = 12
ARG_ERROR_CODES = frozenset({"INVALID_TOOL_ARGUMENTS", "UNKNOWN_TOOL"})
TOOL_LIMIT_ANSWER = "本轮查询已达到工具调用轮数上限，请缩小查询条件或指定一个具体活动。"
ARG_RETRY_EXHAUSTED_ANSWER = "当前查询条件存在格式或范围问题，请核对日期、活动或记录信息后重新说明。"
TOOL_DEFINITIONS = [*READ_TOOL_DEFINITIONS, *ACTION_TOOL_DEFINITIONS, *RULE_TOOL_DEFINITIONS]
_UNGROUNDED_RULE_CLAIM_RE = re.compile(
    r"(?:我?已(?:经)?(?:查询|查证|检索|核对|查阅)[^。！？\n]{0,20}(?:平台|公开|站内|相关)?(?:规则|条款|政策|说明))"
    r"|(?:(?:现有|当前|平台)(?:公开|站内)?规则(?:库)?(?:中)?未(?:规定|涵盖|提及|包含|收录))"
    r"|(?:未(?:在|从)[^。！？\n]{0,12}(?:公开|平台|站内)?规则(?:库)?(?:中)?(?:查到|找到|检索到|规定|涵盖))"
    r"|(?:(?:公开|平台|站内)规则(?:库)?暂时无法连接)"
)
_EXPLICIT_RULE_QUERY_RE = re.compile(
    r"(?:(?:站内|平台|公开|活动|预约|取消|候补|转正|确认卡|签到|退改|账号)[^。！？\n]{0,12}(?:规则|条款|细则|规定|政策|说明|有效期))"
    r"|(?:条款(?:编号)?\s*[A-Za-z0-9_-]{3,})"
)
_OUT_OF_SCOPE_REFUSAL_RE = re.compile(
    r"(?:超出|不属于)[^。！？\n]{0,15}(?:LocalHub|平台)?[^。！？\n]{0,10}(?:服务范围|支持范围)"
)

# 大模型最小接口协议，有 bind_tools 这个方法就算实现了这个接口
class ChatModel(Protocol):
    def bind_tools(self, tools: list[dict]) -> Runnable: ...


class AgentModelError(Exception):
    def __init__(self, code: str, message: str, retryable: bool) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.retryable = retryable


def _trace_from_config(config: RunnableConfig | None) -> TraceCollector | None:
    configurable = (config or {}).get("configurable")
    if not configurable:
        return None
    runtime = configurable.get("runtime")
    return getattr(runtime, "trace_collector", None)


# 准备上下文
def prepare_context(state: AgentState, config: RunnableConfig | None = None) -> dict:
    started_at = perf_counter()
    # 首轮没有候选，从空列表开始。追问时继续使用上一轮保存的候选
    result = {
        "candidate_activities": state.get("candidate_activities", []),
        "candidate_sessions": state.get("candidate_sessions", []),
        "tool_rounds": 0,
        "tool_arg_error_counts": {},
        "tool_retry_exhausted": False,
        "degraded_reason": None,
        "turn_has_tool_success": False,
        "turn_rule_search_called": False,
        "turn_rule_grounding_retried": False,
        "turn_activity_cards": [],
        "turn_citations": [],
        "turn_confirmation_card": None,
        "turn_verified_reservations": [],
        "turn_verified_waitlists": [],
        "final_answer": "",
        "finish_reason": "completed",
    }
    trace = _trace_from_config(config)
    if trace is not None:
        trace.record_node("prepare_context", started_at)
    return result


def _with_recent_action_anchor(
    window: list[AnyMessage],
    recent_actions: tuple[Any, ...],
    recent_actions_incomplete: bool,
) -> list[AnyMessage]:
    anchor = build_recent_actions_anchor(recent_actions, recent_actions_incomplete)
    if not anchor:
        return window
    anchored = list(window)
    for index in range(len(anchored) - 1, -1, -1):
        message = anchored[index]
        if isinstance(message, HumanMessage) and isinstance(message.content, str):
            anchored[index] = HumanMessage(
                id=message.id,
                content=f"{anchor}\n\n用户本轮消息：{message.content}",
            )
            break
    return anchored


# 上下文裁剪
def _model_message_window(messages: list[AnyMessage]) -> list[AnyMessage]:
    start = max(0, len(messages) - MODEL_MESSAGE_LIMIT)
    window = []
    # 工具消息很多时，给本轮用户问题留一个位置。
    for index in range(len(messages) - 1, -1, -1):
        if isinstance(messages[index], HumanMessage):
            if index < start:
                window.append(messages[index])
                start += 1
            break

    index = start
    while index < len(messages):
        message = messages[index]
        index += 1
        if isinstance(message, ToolMessage):
            continue  # 窗口切掉了发起调用的消息，不能单独传工具结果
        if isinstance(message, AIMessage) and (message.tool_calls or message.invalid_tool_calls):
            calls = [*message.tool_calls, *message.invalid_tool_calls]
            results = []
            while index < len(messages) and isinstance(messages[index], ToolMessage):
                results.append(messages[index])
                index += 1
            # 例如 Java 返回 401 时，检查点可能已有调用消息，结果却尚未生成。
            if len(results) == len(calls) and {m.tool_call_id for m in results} == {
                call["id"] for call in calls
            }:
                window.extend([message, *results])
        else:
            window.append(message)
    return window

# 把原始响应变成干净、ID 唯一、可安全存入 SQLite 且可配合下游纠错的标准 AIMessage
def _model_reply_for_checkpoint(reply: AIMessage, messages: list[AnyMessage]) -> AIMessage:
    # 只保存对话文字和受控工具调用，省去模型供应商的原始响应与元数据
    # 准备请求 ID 基于工具调用 ID，因此同一会话里不同调用也不能重用 ID。
    used_ids = {
        call["id"]
        for message in messages if isinstance(message, AIMessage)
        for call in [*message.tool_calls, *message.invalid_tool_calls]
    }

    def call_id(value: str | None) -> str:
        if not value or value in used_ids:
            value = f"call_{uuid4().hex}" # 32 位无横线 UUID
        used_ids.add(value)
        return value

    return AIMessage(
        content=str(reply.text),
        tool_calls=[{**call, "id": call_id(call["id"])} for call in reply.tool_calls],
        invalid_tool_calls=[
            {
                "id": call_id(call["id"]),
                "name": call["name"] or "unknown_tool",
                "args": "{}",  # 纠错时用合法占位 JSON，解析失败的原文不进入历史
            }
            for call in reply.invalid_tool_calls
        ],
    )

# 动态边可以通过一个函数判断当前的状态，然后动态地决定下一步应该跳转到哪个节点
def _after_model(state: AgentState) -> Literal["run_tools", "finalize_response"]:
    if state.get("tool_retry_exhausted") or state.get("degraded_reason"):
        return "finalize_response"
    latest = state["messages"][-1]
    if isinstance(latest, AIMessage) and (latest.tool_calls or latest.invalid_tool_calls) and state["tool_rounds"] < MAX_TOOL_ROUNDS:
        return "run_tools"
    return "finalize_response"

# 统一时区
def _shanghai_iso(local_time: str) -> str:
    # Java 的 LocalDateTime 不带偏移。对浏览器输出 ISO 8601 时补上本地偏移。
    if local_time[10:11] != "T":
        raise LocalHubApiError(502)
    try:
        timestamp = datetime.fromisoformat(local_time)
    except ValueError:
        raise LocalHubApiError(502) from None
    
    if timestamp.tzinfo is not None:
        raise LocalHubApiError(502)
    
    return timestamp.replace(tzinfo=SHANGHAI_TIMEZONE).isoformat()


def _parse_iso_datetime(value: Any) -> datetime | None:
    if not isinstance(value, str) or not value.strip():
        return None
    try:
        parsed = datetime.fromisoformat(value.strip().replace("Z", "+00:00"))
    except ValueError:
        return None
    if parsed.tzinfo is None:
        return parsed.replace(tzinfo=SHANGHAI_TIMEZONE)
    return parsed


def _to_shanghai_display(value: Any) -> tuple[str | None, str | None]:
    parsed = _parse_iso_datetime(value)
    if parsed is None:
        return None, None
    local_dt = parsed.astimezone(SHANGHAI_TIMEZONE)
    return local_dt.isoformat(), local_dt.strftime("%Y-%m-%d %H:%M")


def _format_action_tool_result_for_model(result: dict[str, Any]) -> dict[str, Any]:
    """将操作工具结果中的 UTC 时间转为北京时间并补充权威有效时长，避免模型误报 UTC 或编造有效期。"""
    data = result.get("data")
    if not isinstance(data, dict):
        return result
    model_data = dict(data)
    for key in ("createdAt", "expiresAt", "confirmedAt"):
        iso_val, _ = _to_shanghai_display(model_data.get(key))
        if iso_val is not None:
            model_data[key] = iso_val
    card = model_data.get("card")
    starts_hm = ends_hm = None
    if isinstance(card, dict):
        model_card = dict(card)
        starts_iso, starts_hm = _to_shanghai_display(model_card.get("startsAt"))
        ends_iso, ends_hm = _to_shanghai_display(model_card.get("endsAt"))
        if starts_iso is not None:
            model_card["startsAt"] = starts_iso
        if ends_iso is not None:
            model_card["endsAt"] = ends_iso
        model_data["card"] = model_card

    created_dt = _parse_iso_datetime(data.get("createdAt"))
    expires_dt = _parse_iso_datetime(data.get("expiresAt"))
    _, expires_hm = _to_shanghai_display(data.get("expiresAt"))
    notices: list[str] = []
    if starts_hm and ends_hm:
        end_part = ends_hm[11:] if starts_hm[:10] == ends_hm[:10] else ends_hm
        notices.append(f"场次时间（北京时间）：{starts_hm} - {end_part}")
    if created_dt is not None and expires_dt is not None:
        valid_seconds = round((expires_dt - created_dt).total_seconds())
        if valid_seconds > 0:
            valid_minutes = max(1, round(valid_seconds / 60))
            model_data["validDurationMinutes"] = valid_minutes
            expiry_suffix = f"（截止 {expires_hm} 北京时间）" if expires_hm else ""
            notices.append(f"确认卡片有效期：{valid_minutes} 分钟{expiry_suffix}")
    elif expires_hm:
        notices.append(f"确认卡片截止时间（北京时间）：{expires_hm}")
    if notices:
        model_data["displayTimeNotice"] = (
            "；".join(notices) + "。回复用户时请直接复述以上北京时间与有效分钟数，切勿自行换算或改写为其他时长。"
        )
    return {**result, "data": model_data}


def _latest_human_query(messages: list[AnyMessage]) -> str:
    for message in reversed(messages):
        if isinstance(message, HumanMessage) and isinstance(message.content, str):
            text = message.content.strip()
            if text:
                return text
    return ""


def _forced_rule_search_query(
    state: AgentState,
    reply: AIMessage,
    runtime: AgentRuntimeContext | None,
) -> str | None:
    """拦截未调用 search_rules 却声称已查证/跳过规则检索的回答，强制触发一次真实规则检索。"""
    if (
        runtime is None
        or runtime.rule_searcher is None
        or state.get("turn_rule_search_called")
        or state.get("turn_rule_grounding_retried")
        or state.get("tool_retry_exhausted")
        or state.get("degraded_reason")
        or state.get("tool_rounds", 0) >= MAX_TOOL_ROUNDS
        or reply.tool_calls
        or reply.invalid_tool_calls
    ):
        return None
    user_query = _latest_human_query(state["messages"])
    if not user_query:
        return None
    answer_text = reply.text.strip()
    if _UNGROUNDED_RULE_CLAIM_RE.search(answer_text):
        return user_query[:200]
    if (
        not state.get("turn_has_tool_success")
        and _EXPLICIT_RULE_QUERY_RE.search(user_query)
        and not _OUT_OF_SCOPE_REFUSAL_RE.search(answer_text)
    ):
        return user_query[:200]
    return None

# 调用工具
async def run_tools(state: AgentState, config: RunnableConfig) -> dict:
    node_started = perf_counter()
    # configurable 传递本次请求的运行参数，不属于 AgentState 的持久化字段
    configurable = config.get("configurable")
    if not configurable or "runtime" not in configurable:
        raise RuntimeError("缺少 Agent 运行上下文")
    
    runtime: AgentRuntimeContext = configurable["runtime"]
    trace = runtime.trace_collector
    latest = state["messages"][-1]
    if not isinstance(latest, AIMessage): return {}

    updates: dict[str, Any] = {"tool_rounds": state["tool_rounds"] + 1}
    rule_turn_budget_remaining = state["rule_turn_budget_remaining"]
    turn_rule_search_called = bool(state.get("turn_rule_search_called"))
    tool_messages = []
    # 多次查看活动详情，转为字典以实现覆盖旧卡片和卡片去重
    turn_cards = {card["sessionId"]: card for card in state["turn_activity_cards"]}
    turn_citations = {c["citationId"]: c for c in state.get("turn_citations", [])}
    confirmation_card = state.get("turn_confirmation_card")
    prev_arg_counts = dict(state.get("tool_arg_error_counts") or {})
    failed_arg_buckets: set[str] = set()
    tool_retry_exhausted = bool(state.get("tool_retry_exhausted", False))
    turn_has_tool_success = bool(state.get("turn_has_tool_success", False))
    verified_reservations = tuple(state.get("turn_verified_reservations") or ())
    verified_waitlists = tuple(state.get("turn_verified_waitlists") or ())

    for index, call in enumerate([*latest.tool_calls, *latest.invalid_tool_calls]):
        name = call["name"] or ""
        args = call["args"]
        tool_call_id = call["id"] or ""
        tool_bucket = sanitize_tool_name(name)
        is_retry = prev_arg_counts.get(tool_bucket, 0) > 0
        tool_started = perf_counter()
        retrieval_trace = None
        result: dict[str, Any]
        if index >= MAX_TOOL_CALLS_PER_ROUND:
            result = {"error": {
                "code": "TOOL_BATCH_LIMIT",
                "message": "单轮并行工具调用过多，请减少本轮调用数量。",
            }}
        elif isinstance(args, dict):
            try:
                if runtime.emit_status:
                    if name == "prepare_action":
                        runtime.emit_status("preparing", "正在准备确认卡片")
                    elif name in RULE_TOOLS:
                        runtime.emit_status("reading", "正在查阅公开规则")
                    else:
                        runtime.emit_status("reading", "正在查询数据")
                if name in ACTION_TOOLS:
                    result = await execute_action_tool(
                        name, args, runtime, tool_call_id=tool_call_id, turn_confirmation_card=confirmation_card,
                        verified_reservations=verified_reservations, verified_waitlists=verified_waitlists,
                    )
                elif name in RULE_TOOLS:
                    turn_rule_search_called = True
                    started = perf_counter()
                    result, retrieval_trace = await execute_rule_tool_with_trace(
                        name, args, runtime, remaining_turn_budget=rule_turn_budget_remaining,
                    )
                    rule_turn_budget_remaining = max(0.0, rule_turn_budget_remaining - (perf_counter() - started))
                    updates["rule_turn_budget_remaining"] = rule_turn_budget_remaining
                    if retrieval_trace is not None:
                        logger.info("search_rules", extra={
                            "queryLength": len(args["query"]), "retrieval": sanitize_retrieval(retrieval_trace),
                        })
                else:
                    result = await execute_read_tool(name, args, runtime)
            except LocalHubApiError as error:
                if trace is not None:
                    trace.record_tool(
                        name, args, tool_started, status="error",
                        error_code=f"HTTP_{error.status_code}", is_retry=is_retry,
                    )
                    trace.record_node("run_tools", node_started, status="error")
                raise  # 包括 Java 401，终止本轮，由 SSE 层发出错误
            except Exception:
                if trace is not None:
                    trace.record_tool(
                        name, args, tool_started, status="error",
                        error_code="TOOL_RUNTIME_ERROR", is_retry=is_retry,
                    )
                    trace.record_node("run_tools", node_started, status="error")
                # LangGraph 会持久化节点异常的摘要，因此也在节点边界固定错误文案
                raise RuntimeError("执行工具时发生错误") from None
        else:
            result = {"error": {
                "code": "INVALID_TOOL_ARGUMENTS",
                "message": "工具参数必须是合法的 JSON 对象，请更正后重试。",
            }}

        error_info = result.get("error")
        if isinstance(error_info, dict):
            error_code = str(error_info.get("code") or "TOOL_ERROR")
            if error_code in ARG_ERROR_CODES:
                failed_arg_buckets.add(tool_bucket)
                if prev_arg_counts.get(tool_bucket, 0) >= 1:
                    tool_retry_exhausted = True
                    result = {"error": {
                        "code": error_code,
                        "message": "该参数多次校验未通过，参数纠错次数已用尽。请停止调用工具，直接用通俗中文向用户说明缺少或需要核对的条件。",
                    }}
            if trace is not None:
                trace.record_tool(
                    name, args, tool_started, status="error", error_code=error_code, is_retry=is_retry,
                    retrieval=retrieval_trace,
                )
        else:
            turn_has_tool_success = True
            if trace is not None:
                if is_retry:
                    trace.self_corrections += 1
                trace.record_tool(name, args, tool_started, status="success", is_retry=is_retry, retrieval=retrieval_trace)

        tool_payload = (
            _format_action_tool_result_for_model(result)
            if name in ACTION_TOOLS and "data" in result
            else result
        )
        tool_messages.append(ToolMessage(
            content=json.dumps(tool_payload, ensure_ascii=False),
            name=name,
            tool_call_id=call["id"],
            status="error" if "error" in result else "success",
        ))
        # error 情况
        if "data" not in result:
            continue

        data = result["data"]
        if name == "search_activities":
            updates["candidate_activities"] = [
                {
                    "position": position,
                    "activityId": activity["id"],
                    "title": activity["title"],
                    "venueName": activity.get("venueName"),
                    "city": activity.get("city"),
                    "district": activity.get("district"),
                    "nextSessionStartTime": activity.get("nextSessionStartTime"),
                }
                for position, activity in enumerate(data["records"], start=1)
            ]
            updates["candidate_sessions"] = [] # 新候选活动列表，旧的场次就要全部清空
        elif name == "get_activity_detail":
            cards: list[ActivityCard] = [
                {
                    "activityId": data["id"],
                    "sessionId": session["id"],
                    "title": data["title"],
                    "startsAt": _shanghai_iso(session["startTime"]),
                    "endsAt": _shanghai_iso(session["endTime"]),
                    "remainingCapacity": session["remainingCapacity"],
                }
                for session in data["sessions"]
            ]
            updates["candidate_sessions"] = [
                {
                    "position": position,
                    "activityId": card["activityId"],
                    "activityTitle": card["title"],
                    "sessionId": card["sessionId"],
                    "startsAt": card["startsAt"],
                    "endsAt": card["endsAt"],
                    "remainingCapacity": card["remainingCapacity"],
                }
                for position, card in enumerate(cards, start=1)
            ]
            turn_cards.update({card["sessionId"]: card for card in cards})
            
            if runtime.emit_cards:
                runtime.emit_cards(cards)
        elif name in ("list_my_reservations", "list_my_waitlists"):
            state_key, cancelable_status = (
                ("turn_verified_reservations", "CONFIRMED") if name == "list_my_reservations"
                else ("turn_verified_waitlists", "WAITING")
            )
            updates[state_key] = [
                {"targetId": record["id"], "sessionId": record["sessionId"]}
                for record in data["records"]
                if record.get("status") == cancelable_status and record.get("sessionId")
            ]
        elif name == "search_rules" and data["matched"] and data["hits"]:
            for hit in data["hits"]:
                turn_citations[hit["citationId"]] = Citation(
                    citationId=hit["citationId"],
                    title=hit["title"],
                    source=hit["source"],
                    excerpt=hit["excerpt"],
                )
            if runtime.emit_citations:
                runtime.emit_citations(list(turn_citations.values()))
        elif name == "prepare_action" and data["status"] == "PENDING":
            confirmation_card = ConfirmationCard(
                actionId=data["actionId"],
                actionType=data["actionType"],
                sessionId=data["sessionId"],
                activityTitle=data["card"]["activityTitle"],
                startsAt=data["card"]["startsAt"],
                endsAt=data["card"]["endsAt"],
                expiresAt=data["expiresAt"],
                summary=data["card"]["summary"],
            )
            if runtime.emit_confirmation_card:
                runtime.emit_confirmation_card(confirmation_card)

    for bucket in failed_arg_buckets:
        prev_arg_counts[bucket] = prev_arg_counts.get(bucket, 0) + 1
    updates["messages"] = tool_messages
    updates["tool_arg_error_counts"] = prev_arg_counts
    updates["tool_retry_exhausted"] = tool_retry_exhausted
    updates["turn_has_tool_success"] = turn_has_tool_success
    updates["turn_rule_search_called"] = turn_rule_search_called
    updates["turn_activity_cards"] = list(turn_cards.values())
    updates["turn_citations"] = list(turn_citations.values())
    updates["turn_confirmation_card"] = confirmation_card
    if trace is not None:
        trace.set_citation_ids(list(turn_citations.keys()))
        trace.record_node("run_tools", node_started)
    return updates


# 互动卡片是否已过期
def _is_confirmation_card_active(card: ConfirmationCard) -> bool:
    try:
        expires_at = datetime.fromisoformat(card["expiresAt"].replace("Z", "+00:00"))
        if expires_at.tzinfo is None:
            expires_at = expires_at.replace(tzinfo=SHANGHAI_TIMEZONE)
        return expires_at > datetime.now(UTC)
    except (ValueError, KeyError, TypeError):
        return False


# 模型降级后的回复
def _build_degraded_answer(state: AgentState) -> str | None:
    card = state.get("turn_confirmation_card")
    if card is not None:
        if _is_confirmation_card_active(card):
            return "当前对话服务繁忙，但您的操作确认卡片已准备好，请核对上方卡片信息后点击确认或取消。"
        return "当前对话服务繁忙，刚才生成的确认卡片可能已过期，请点击卡片查询最新状态或稍后重新发起操作。"
    has_cards = bool(state.get("turn_activity_cards"))
    has_citations = bool(state.get("turn_citations"))
    if has_cards and has_citations:
        return "当前对话服务繁忙，已为您保留上方查到的活动场次与规则参考，您可直接查看或稍后继续提问。"
    if has_cards:
        return "当前对话服务繁忙，已为您保留上方查到的活动场次卡片，您可直接点选或稍后继续提问。"
    if has_citations:
        return "当前对话服务繁忙，已为您保留上方查到的公开规则参考，您可先展开查看或稍后继续提问。"
    if state.get("turn_has_tool_success"):
        return "当前对话服务繁忙，已完成部分数据查询但暂时无法整理完整回复，请稍后重试。"
    return None


# 完成最后的回复
def finalize_response(state: AgentState, config: RunnableConfig | None = None) -> dict:
    node_started = perf_counter()
    latest = state["messages"][-1]
    awaiting_confirmation = state.get("turn_confirmation_card") is not None
    if isinstance(latest, AIMessage) and (latest.tool_calls or latest.invalid_tool_calls):
        if awaiting_confirmation:
            answer = "已准备确认卡片，请点击卡片上的确认或取消按钮。"
        elif state.get("tool_retry_exhausted"):
            answer = ARG_RETRY_EXHAUSTED_ANSWER
        else:
            answer = TOOL_LIMIT_ANSWER
    else:
        raw_answer = latest.text.strip() or "本轮未得到可展示的回复，请换个问题或稍后重试。"
        answer = sanitize_user_facing_answer(raw_answer)

    trace = _trace_from_config(config)
    if trace is not None:
        trace.record_node(
            "finalize_response",
            node_started,
            status="degraded" if state.get("degraded_reason") else "ok",
        )
    return {
        # 同 ID 覆盖最后一条需回复消息，使下轮历史保留实际发给用户的答复
        "messages": [AIMessage(id=latest.id, content=answer)],
        "final_answer": answer,
        "finish_reason": "awaiting_confirmation" if awaiting_confirmation else "completed",
    }


def build_agent_graph(
    checkpointer: AsyncSqliteSaver, settings: Settings, chat_model: ChatModel | None = None
) -> CompiledStateGraph:
    raw_model: Any = None
    bound_model: Runnable | None = None

    def prepare_turn(state: AgentState, config: RunnableConfig) -> dict:
        return {**prepare_context(state, config), "rule_turn_budget_remaining": settings.rule_turn_budget_seconds}

    async def finish_turn(state: AgentState, config: RunnableConfig) -> dict:
        # 与快照切换、GC 在同一事件循环内修改引用计数。
        runtime = (config.get("configurable") or {}).get("runtime")
        if isinstance(runtime, AgentRuntimeContext):
            runtime.rule_snapshot_pin.release()
        return finalize_response(state, config)

    async def call_model(state: AgentState, config: RunnableConfig | None = None) -> dict:
        nonlocal raw_model, bound_model  # 内部函数想修改外层函数的局部变量时必须声明 nonlocal
        node_started = perf_counter()
        trace = _trace_from_config(config)
        if bound_model is None:
            model = chat_model
            if model is None:
                if not settings.dashscope_base_url or not settings.dashscope_api_key:
                    if trace is not None:
                        trace.record_node("call_model", node_started, status="error")
                    raise AgentModelError(
                        "MODEL_NOT_CONFIGURED",
                        "对话模型尚未配置，请联系管理员。",
                        False,
                    )
                model = ChatOpenAI(
                    model=settings.llm_model,
                    base_url=str(settings.dashscope_base_url),
                    api_key=settings.dashscope_api_key,
                    timeout=settings.llm_timeout_seconds,
                    max_retries=0,
                )
            raw_model = model
            bound_model = model.bind_tools(TOOL_DEFINITIONS)

        runtime: AgentRuntimeContext | None = ((config or {}).get("configurable") or {}).get("runtime")
        recent_actions = runtime.recent_actions if runtime is not None else ()
        recent_actions_incomplete = runtime.recent_actions_incomplete if runtime is not None else False
        system_message = build_system_message(
            state,
            recent_actions=recent_actions,
            recent_actions_incomplete=recent_actions_incomplete,
        )
        window = _with_recent_action_anchor(
            _model_message_window(state["messages"]),
            recent_actions,
            recent_actions_incomplete,
        )
        messages = [system_message, *window]
        use_unbound = bool(state.get("tool_retry_exhausted")) and callable(getattr(raw_model, "ainvoke", None))
        invoker = raw_model if use_unbound else bound_model

        budget_deadline = perf_counter() + settings.llm_retry_total_budget_seconds
        last_error: AgentModelError | None = None
        for attempt in range(settings.llm_max_retries + 1):
            if trace is not None:
                trace.record_model_attempt(is_retry=attempt > 0)
            remaining = budget_deadline - perf_counter()
            attempt_timeout = min(settings.llm_timeout_seconds, max(0.05, remaining))
            transient = False
            try:
                async with asyncio.timeout(attempt_timeout):
                    reply = await invoker.ainvoke(messages)
                if trace is not None:
                    trace.record_token_usage(reply)
                    trace.record_node("call_model", node_started)
                if state.get("tool_retry_exhausted") and (reply.tool_calls or reply.invalid_tool_calls):
                    plain_text = reply.text.strip() or ARG_RETRY_EXHAUSTED_ANSWER
                    return {"messages": [AIMessage(id=str(uuid4()), content=plain_text)]}
                forced_query = _forced_rule_search_query(state, reply, runtime)
                if forced_query is not None:
                    forced_call = AIMessage(
                        content="",
                        tool_calls=[{
                            "id": f"call_{uuid4().hex}",
                            "name": "search_rules",
                            "args": {"query": forced_query},
                        }],
                    )
                    return {
                        "messages": [_model_reply_for_checkpoint(forced_call, state["messages"])],
                        "turn_rule_grounding_retried": True,
                    }
                return {"messages": [_model_reply_for_checkpoint(reply, state["messages"])]}
            except AgentModelError:
                if trace is not None:
                    trace.record_node("call_model", node_started, status="error")
                raise
            except (TimeoutError, APITimeoutError, httpx.TimeoutException):
                last_error = AgentModelError("MODEL_TIMEOUT", "对话模型响应超时，请重试。", True)
                transient = False
            except RateLimitError:
                last_error = AgentModelError(
                    "MODEL_RATE_LIMITED", "对话模型暂时限流，请稍后重试。", True
                )
                transient = True
            except APIConnectionError:
                last_error = AgentModelError(
                    "MODEL_ERROR", "对话模型连接异常，请稍后重试。", True
                )
                transient = True
            except APIStatusError as error:
                is_5xx = error.status_code >= 500
                last_error = AgentModelError(
                    "MODEL_ERROR", "对话模型未能处理本次请求。", is_5xx
                )
                transient = is_5xx
            except Exception:
                last_error = AgentModelError(
                    "MODEL_ERROR", "对话模型暂时不可用，请稍后重试。", True
                )
                transient = False

            if transient and attempt < settings.llm_max_retries:
                delay = settings.llm_retry_base_delay_seconds * (2 ** attempt)
                if perf_counter() + delay < budget_deadline:
                    if delay > 0:
                        await asyncio.sleep(delay)
                    continue
            break

        assert last_error is not None
        degraded_answer = _build_degraded_answer(state)
        if degraded_answer is not None:
            if trace is not None:
                trace.record_node("call_model", node_started, status="degraded")
            return {
                "messages": [AIMessage(id=str(uuid4()), content=degraded_answer)],
                "degraded_reason": last_error.code,
            }
        if trace is not None:
            trace.record_node("call_model", node_started, status="error")
        raise last_error

# 每个节点都是一个接收当前状态作为输入、并返回一个更新后的状态作为输出的 Python 函数。节点是执行具体工作的单元。
# 边负责连接节点，定义工作流的方向。
    graph = StateGraph(AgentState)
    graph.add_node("prepare_context", prepare_turn)
    graph.add_node("call_model", call_model)
    graph.add_node("run_tools", run_tools)
    graph.add_node("finalize_response", finish_turn)
    graph.add_edge(START, "prepare_context")
    graph.add_edge("prepare_context", "call_model")
    graph.add_conditional_edges("call_model", _after_model) 
    graph.add_edge("run_tools", "call_model")
    graph.add_edge("finalize_response", END)
    return graph.compile(checkpointer=checkpointer)
