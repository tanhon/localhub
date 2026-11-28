import asyncio
import re
from collections import defaultdict
from typing import NotRequired, TypedDict
from uuid import UUID, uuid4

import httpx
from fastapi import APIRouter, FastAPI, HTTPException, Request, status
from langgraph.checkpoint.base import BaseCheckpointSaver
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.graph import END, START, StateGraph
from pydantic import BaseModel, Field

from _22_activity_detail_tool_call import get_activity_detail, lookup_activity


SESSION_END_QUESTION = re.compile(r"第\s*([一二三四五六七八九十]|[0-9]{1,9})\s*场(?:几点|什么时候)结束")
CHINESE_SESSION_NUMBERS = {text: number for number, text in enumerate("一二三四五六七八九十", start=1)}


class ConversationState(TypedDict):
    message: str
    answer: NotRequired[str]
    activity_id: NotRequired[int | None]
    session_ids: NotRequired[list[int]]


async def handle_turn(state: ConversationState) -> dict:
    message = state["message"]
    follow_up = message.strip().rstrip("？?。").removeprefix("那")
    if follow_up in {"场几点结束", "场什么时候结束"}:
        return {"answer": "你想查上次展示的第几场？"}

    reference = SESSION_END_QUESTION.fullmatch(follow_up)
    if reference is None:
        lookup = await lookup_activity(message)
        return {
            "answer": lookup.answer,
            "activity_id": lookup.activity_id,
            "session_ids": lookup.session_ids,
        }

    activity_id = state.get("activity_id")
    session_ids = state.get("session_ids", [])
    if activity_id is None or not session_ids:
        return {"answer": "这段会话里还没有可引用的场次，请先查询一项活动的公开场次。"}

    position_text = reference.group(1)
    position = int(CHINESE_SESSION_NUMBERS.get(position_text, position_text))
    if not 1 <= position <= len(session_ids):
        return {"answer": f"上次共展示 {len(session_ids)} 场，请指定第 1 到第 {len(session_ids)} 场。"}

    session_id = session_ids[position - 1]
    detail = await get_activity_detail.ainvoke({"activity_id": activity_id})

    for session in detail["sessions"]:
        if session["session_id"] == session_id:
            end_time = session["end_time"].replace("T", " ")
            return {"answer": f"上次展示的第{position_text}场（场次 ID {session_id}）在 {end_time} 结束。"}

    return {"answer": f"上次展示的第{position_text}场现在没有可展示的详情，请重新查询这项活动。"}


def build_conversation_graph(checkpointer: BaseCheckpointSaver):
    return (
        StateGraph(ConversationState)
        .add_node("handle_turn", handle_turn)
        .add_edge(START, "handle_turn")
        .add_edge("handle_turn", END)
        .compile(checkpointer=checkpointer)
    )


class ChatRequest(BaseModel):
    message: str = Field(min_length=3)
    conversation_id: UUID | None = None


class ChatResponse(BaseModel):
    conversation_id: UUID
    answer: str
    session_ids: list[int]


router = APIRouter()


@router.post("/chat")
async def chat(request: ChatRequest, http_request: Request) -> ChatResponse:
    conversation_id = request.conversation_id or uuid4()
    return await run_conversation(request.message, conversation_id, http_request.app)


async def run_conversation(message: str, conversation_id: UUID, app: FastAPI) -> ChatResponse:
    conversation_graph = app.state.conversation_graph
    conversation_locks: dict[UUID, asyncio.Lock] = app.state.conversation_locks
    try:
        async with conversation_locks[conversation_id]:
            result = await conversation_graph.ainvoke(
                {"message": message},
                config={"configurable": {"thread_id": str(conversation_id)}},
            )
    except httpx.TimeoutException as exc:
        raise HTTPException(status.HTTP_504_GATEWAY_TIMEOUT, "LocalHub 活动接口响应超时。") from exc
    except httpx.HTTPError as exc:
        raise HTTPException(status.HTTP_502_BAD_GATEWAY, "LocalHub 活动查询失败。") from exc

    return ChatResponse(
        conversation_id=conversation_id,
        answer=result["answer"],
        session_ids=result.get("session_ids", []),
    )


app = FastAPI(title="LocalHub 活动会话练习")
app.state.conversation_graph = build_conversation_graph(InMemorySaver())
app.state.conversation_locks = defaultdict(asyncio.Lock)
app.include_router(router)
