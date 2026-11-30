import asyncio
import json
from datetime import datetime
from typing import Literal, Protocol
from uuid import uuid4

import httpx
from langchain_core.messages import AIMessage, AnyMessage, HumanMessage, ToolMessage
from langchain_core.runnables import Runnable, RunnableConfig
from langchain_openai import ChatOpenAI
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver
from langgraph.graph import END, START, StateGraph
from langgraph.graph.state import CompiledStateGraph
from openai import APIStatusError, APITimeoutError, RateLimitError

from app.agent.prompts import SHANGHAI_TIMEZONE, build_system_message
from app.agent.state import ActivityCard, AgentRuntimeContext, AgentState
from app.clients.localhub import LocalHubApiError
from app.config import Settings
from app.tools.read_tools import TOOL_DEFINITIONS, execute_read_tool


MAX_TOOL_ROUNDS = 4
MODEL_MESSAGE_LIMIT = 12
TOOL_LIMIT_ANSWER = "本轮查询已达到工具调用轮数上限，请缩小查询条件或指定一个具体活动。"


class ChatModel(Protocol):
    def bind_tools(self, tools: list[dict]) -> Runnable: ...


class AgentModelError(Exception):
    def __init__(self, code: str, message: str, retryable: bool) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.retryable = retryable


def prepare_context(state: AgentState) -> dict:
    # 首轮没有候选，从空列表开始。追问时继续使用上一轮保存的候选。
    return {
        "candidate_activities": state.get("candidate_activities", []),
        "candidate_sessions": state.get("candidate_sessions", []),
        "tool_rounds": 0,
        "turn_activity_cards": [],
        "final_answer": "",
        "finish_reason": "completed",
    }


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
            continue  # 窗口切掉了发起调用的消息，不能单独传工具结果。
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


def _model_reply_for_checkpoint(reply: AIMessage) -> AIMessage:
    # 只保存对话文字和受控工具调用，省去模型供应商的原始响应与元数据。
    used_ids = set()

    def call_id(value: str | None) -> str:
        if not value or value in used_ids:
            value = f"call_{uuid4().hex}"
        used_ids.add(value)
        return value

    return AIMessage(
        content=str(reply.text),
        tool_calls=[{**call, "id": call_id(call["id"])} for call in reply.tool_calls],
        invalid_tool_calls=[
            {
                "id": call_id(call["id"]),
                "name": call["name"] or "unknown_tool",
                "args": "{}",  # 纠错时用合法占位 JSON，解析失败的原文不进入历史。
            }
            for call in reply.invalid_tool_calls
        ],
    )


def _after_model(state: AgentState) -> Literal["run_tools", "finalize_response"]:
    latest = state["messages"][-1]
    if (latest.tool_calls or latest.invalid_tool_calls) and state["tool_rounds"] < MAX_TOOL_ROUNDS:
        return "run_tools"
    return "finalize_response"


def _shanghai_iso(local_time: str) -> str:
    # Java LocalDateTime 不带偏移。对浏览器输出 ISO 8601 时补上本地偏移。
    if local_time[10:11] != "T":
        raise LocalHubApiError(502)
    try:
        timestamp = datetime.fromisoformat(local_time)
    except ValueError:
        raise LocalHubApiError(502) from None
    if timestamp.tzinfo is not None:
        raise LocalHubApiError(502)
    return timestamp.replace(tzinfo=SHANGHAI_TIMEZONE).isoformat()


async def run_tools(state: AgentState, config: RunnableConfig) -> dict:
    # configurable 传递本次请求的运行参数，不属于 AgentState 的持久化字段。
    runtime: AgentRuntimeContext = config["configurable"]["runtime"]
    if runtime.emit_status:
        runtime.emit_status("reading", "正在查询 LocalHub 数据")

    latest = state["messages"][-1]
    updates = {"tool_rounds": state["tool_rounds"] + 1}
    tool_messages = []
    turn_cards = {card["sessionId"]: card for card in state["turn_activity_cards"]}
    for call in [*latest.tool_calls, *latest.invalid_tool_calls]:
        name, args = call["name"], call["args"]
        if isinstance(args, dict):
            try:
                result = await execute_read_tool(name, args, runtime)
            except LocalHubApiError:
                raise  # 包括 Java 401，终止本轮，由 SSE 层发出错误。
            except Exception:
                # LangGraph 会持久化节点异常的摘要，因此也在节点边界固定错误文案。
                raise RuntimeError("读取 LocalHub 数据时发生错误") from None
        else:
            result = {"error": {
                "code": "INVALID_TOOL_ARGUMENTS",
                "message": "工具参数必须是合法的 JSON 对象，请更正后重试。",
            }}

        tool_messages.append(ToolMessage(
            content=json.dumps(result, ensure_ascii=False),
            name=name,
            tool_call_id=call["id"],
            status="error" if "error" in result else "success",
        ))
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
            updates["candidate_sessions"] = []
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

    updates["messages"] = tool_messages
    updates["turn_activity_cards"] = list(turn_cards.values())
    return updates


def finalize_response(state: AgentState) -> dict:
    latest = state["messages"][-1]
    if latest.tool_calls or latest.invalid_tool_calls:
        answer = TOOL_LIMIT_ANSWER
    else:
        answer = latest.text.strip() or "本轮未得到可展示的回复，请换个问法或稍后重试。"
    return {
        # 同 ID 覆盖最后一条 AI 消息，使下轮历史保留实际发给用户的答复。
        "messages": [AIMessage(id=latest.id, content=answer)],
        "final_answer": answer,
        "finish_reason": "completed",
    }


def build_agent_graph(
    checkpointer: AsyncSqliteSaver, settings: Settings, chat_model: ChatModel | None = None
) -> CompiledStateGraph:
    bound_model = None

    async def call_model(state: AgentState) -> dict:
        nonlocal bound_model
        try:
            if bound_model is None:
                model = chat_model
                if model is None:
                    if not settings.dashscope_base_url or not settings.dashscope_api_key:
                        raise AgentModelError(
                            "MODEL_NOT_CONFIGURED", "对话模型尚未配置，请联系管理员。", False
                        )
                    model = ChatOpenAI(
                        model=settings.llm_model,
                        base_url=str(settings.dashscope_base_url),
                        api_key=settings.dashscope_api_key,
                        timeout=settings.llm_timeout_seconds,
                        max_retries=0,
                    )
                bound_model = model.bind_tools(TOOL_DEFINITIONS)

            messages = [build_system_message(state), *_model_message_window(state["messages"])]
            async with asyncio.timeout(settings.llm_timeout_seconds):
                reply = await bound_model.ainvoke(messages)
            return {"messages": [_model_reply_for_checkpoint(reply)]}
        except AgentModelError:
            raise
        except (TimeoutError, APITimeoutError, httpx.TimeoutException):
            raise AgentModelError("MODEL_TIMEOUT", "对话模型响应超时，请重试。", True) from None
        except RateLimitError:
            raise AgentModelError(
                "MODEL_RATE_LIMITED", "对话模型暂时限流，请稍后重试。", True
            ) from None
        except APIStatusError as error:
            raise AgentModelError(
                "MODEL_ERROR", "对话模型未能处理本次请求。", error.status_code >= 500
            ) from None
        except Exception:
            raise AgentModelError(
                "MODEL_ERROR", "对话模型暂时不可用，请稍后重试。", True
            ) from None

    graph = StateGraph(AgentState)
    graph.add_node("prepare_context", prepare_context)
    graph.add_node("call_model", call_model)
    graph.add_node("run_tools", run_tools)
    graph.add_node("finalize_response", finalize_response)
    graph.add_edge(START, "prepare_context")
    graph.add_edge("prepare_context", "call_model")
    graph.add_conditional_edges("call_model", _after_model)
    graph.add_edge("run_tools", "call_model")
    graph.add_edge("finalize_response", END)
    return graph.compile(checkpointer=checkpointer)
