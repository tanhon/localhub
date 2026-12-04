import asyncio
import json
from collections.abc import AsyncGenerator, Mapping
from contextlib import suppress
from typing import Annotated, Any, TypedDict
from uuid import uuid4

import anyio
from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import StreamingResponse
from langchain_core.messages import HumanMessage
from langsmith import tracing_context
from pydantic import BaseModel, StringConstraints
from starlette.types import Receive, Scope, Send

from app.agent.graph import AgentModelError
from app.agent.state import ActivityCard, AgentRuntimeContext, Citation, ConfirmationCard, Stage
from app.auth.dependencies import (
    AuthenticatedContext,
    require_authenticated_user,
    require_authenticated_write,
)
from app.clients.localhub import NO_STORE
from app.storage.conversations import ConversationDetail, ConversationStore, ConversationSummary


router = APIRouter(prefix="/api/v1/conversations")


class ConversationList(TypedDict):
    items: list[ConversationSummary]

# 把已经初始化好的 ConversationStore 单例取出来注入给路由函数
async def get_conversation_store(request: Request) -> ConversationStore:
    return request.app.state.conversation_store


@router.post("", status_code=201)
async def create_conversation(
    user: Annotated[AuthenticatedContext, Depends(require_authenticated_write)],
    store: Annotated[ConversationStore, Depends(get_conversation_store)],
) -> ConversationSummary:
    return await store.create_conversation(user.user_id)


@router.get("")
async def list_conversations(
    user: Annotated[AuthenticatedContext, Depends(require_authenticated_user)],
    store: Annotated[ConversationStore, Depends(get_conversation_store)],
) -> ConversationList:
    return {"items": await store.list_conversations(user.user_id)}


@router.get("/{conversation_id}")
async def get_conversation(
    conversation_id: str,
    user: Annotated[AuthenticatedContext, Depends(require_authenticated_user)],
    store: Annotated[ConversationStore, Depends(get_conversation_store)],
) -> ConversationDetail:
    conversation = await store.get_conversation_detail(conversation_id, user.user_id)
    if conversation is None:
        raise HTTPException(404, "会话不存在", headers=NO_STORE)
    return conversation


class MessageRequest(BaseModel):
    content: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1)]


class ConversationStreamResponse(StreamingResponse):
    media_type = "text/event-stream"

    def __init__(
        self, events: AsyncGenerator[str, None], active: set[str], conversation_id: str
    ) -> None:
        super().__init__(events, headers=NO_STORE)
        self._events = events
        self._active = active
        self._conversation_id = conversation_id

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        try:
            async with anyio.create_task_group() as group:
                # 等待模型期间也监听断开，不依赖下一次发送才发现连接已关闭。
                async def watch_disconnect() -> None:
                    await self.listen_for_disconnect(receive)
                    group.cancel_scope.cancel()

                group.start_soon(watch_disconnect)
                try:
                    await self.stream_response(send)
                except OSError:
                    # ASGI 服务也可能通过发送失败报告客户端已断开。
                    pass
                finally:
                    group.cancel_scope.cancel()
        finally:
            try:
                with anyio.CancelScope(shield=True):
                    await self._events.aclose()
            finally:
                self._active.discard(self._conversation_id)


# 把事件名和字典拼成浏览器 SSE 协议要求的文本格式
# ensure_ascii=False 保证中文直接输出
def _event(name: str, data: Mapping[str, Any]) -> str:
    return f"event: {name}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n" # \n\n 为 SSE 协议规定的单条事件结束分隔符

# 开流后出错时，SSE event: error 帧的载荷
class StreamError(TypedDict):
    code: str
    message: str
    retryable: bool


LOCALHUB_STREAM_ERRORS = {
    401: StreamError(code="SESSION_EXPIRED", message="登录已失效，请重新登录。", retryable=False),
    502: StreamError(code="LOCALHUB_BAD_RESPONSE", message="服务端响应异常，请稍后重试。", retryable=True),
    503: StreamError(code="LOCALHUB_UNAVAILABLE", message="服务暂不可用，请稍后重试。", retryable=True),
    504: StreamError(code="LOCALHUB_TIMEOUT", message="查询超时，请稍后重试。", retryable=True),
}


# 事件流异常识别
def _stream_error(error: Exception) -> StreamError:
    if isinstance(error, AgentModelError):
        return StreamError(code=error.code, message=error.message, retryable=error.retryable)
    if isinstance(error, HTTPException) and error.status_code in LOCALHUB_STREAM_ERRORS:
        return LOCALHUB_STREAM_ERRORS[error.status_code]
    
    return StreamError(code="RUN_FAILED", message="本轮执行失败，请稍后重试。", retryable=True)


# SSE 事件流生成器
async def _stream_message(
    request: Request,
    store: ConversationStore,
    user: AuthenticatedContext,
    conversation_id: str,
    content: str,
) -> AsyncGenerator[str, None]:
    # 生成助手本轮所需的元数据 meta ————描述数据本身的信息
    message_id = str(uuid4())
    meta = _event("meta", {
        "conversationId": conversation_id, "runId": str(uuid4()), "messageId": message_id,
    })
    meta_sent = False
    
    try:
        await store.append_message(conversation_id, user.user_id, "user", content)
        meta_sent = True
        yield meta 
        yield _event("status", {"stage": "working", "message": "正在理解问题"}) # 两个 yield 推送元数据到浏览器

        # 边执行、边推送
        # events 用来记录进度
        events: asyncio.Queue[str | None] = asyncio.Queue()

        def emit_status(stage: Stage, message: str) -> None:
            events.put_nowait(_event("status", {"stage": stage, "message": message}))

        def emit_cards(cards: list[ActivityCard]) -> None:
            events.put_nowait(_event("activity_cards", {"items": cards}))

        def emit_citations(citations: list[Citation]) -> None:
            events.put_nowait(_event("citations", {"items": citations}))

        def emit_confirmation_card(card: ConfirmationCard) -> None:
            events.put_nowait(_event("confirmation_card", card))

        runtime = AgentRuntimeContext(
            localhub_client=request.app.state.localhub_client,
            access_token=user.access_token,
            conversation_id=conversation_id,
            emit_status=emit_status,
            emit_cards=emit_cards,
            emit_confirmation_card=emit_confirmation_card,
            rule_searcher=request.app.state.rule_searcher,
            rule_min_score=request.app.state.settings.rule_min_score,
            rule_top_k=request.app.state.settings.rule_top_k,
            emit_citations=emit_citations,
        )

        async def run_graph() -> dict:
            try:
                # 禁用本轮 LangSmith 跟踪，避免额外发送个人查询和异常详情。
                with tracing_context(enabled=False, parent=False):
                    return await request.app.state.agent_graph.ainvoke(
                        {"messages": [HumanMessage(content=content)]},
                        {"configurable": {"thread_id": conversation_id, "runtime": runtime}},
                        durability="sync",  # 开始准备操作前，先保存包含工具调用 ID 的检查点
                    )
            finally:
                # None 通知 SSE 消费端，图已结束，可以取结果或异常
                events.put_nowait(None)

        task = asyncio.create_task(run_graph())
        try:
            while True:
                event = await events.get()
                if event is None:
                    break
                yield event
            result = await task # 取回最终答案
        finally:
            if not task.done():
                task.cancel() # 发生停止信号
                with anyio.CancelScope(shield=True), suppress(asyncio.CancelledError):
                    await task
            elif not task.cancelled():
                # 如果任务中途因失败而结束，仍取出后台任务携带的异常，避免它落入事件循环日志
                task.exception()

        # 把答案分块交给浏览器，然后记录到数据库中，最后标记完成
        answer = result["final_answer"]
        for start in range(0, len(answer), 32):
            yield _event("text_delta", {"delta": answer[start:start + 32]}) 
        await store.append_message(
            conversation_id, user.user_id, "assistant", answer, message_id=message_id
        )
        yield _event("done", {"messageId": message_id, "finishReason": result["finish_reason"]})
    
    except Exception as error:
        if isinstance(error, HTTPException) and error.status_code == 401:
            request.app.state.session_store.delete(user.session_id)
        if not meta_sent:
            yield meta
        yield _event("error", _stream_error(error))


@router.post("/{conversation_id}/messages/stream", status_code=200, response_class=ConversationStreamResponse)
async def stream_conversation_message(
    conversation_id: str,
    body: MessageRequest,
    request: Request,
    user: Annotated[AuthenticatedContext, Depends(require_authenticated_write)],
    store: Annotated[ConversationStore, Depends(get_conversation_store)],
) -> ConversationStreamResponse:
    if not await store.owns_conversation(conversation_id, user.user_id):
        raise HTTPException(404, "会话不存在", headers=NO_STORE)

    active: set[str] = request.app.state.active_conversations
    if conversation_id in active:
        raise HTTPException(409, "此会话已有消息正在处理", headers=NO_STORE)
    if any(secret in body.content for secret in (user.access_token, user.csrf_token, user.session_id)):
        raise HTTPException(422, "请从消息中移除登录凭据", headers=NO_STORE)

    # 检查与加入之间没有 await，同一 worker 内不会被其他请求插入。
    active.add(conversation_id)
    events = _stream_message(request, store, user, conversation_id, body.content)
    return ConversationStreamResponse(events, active, conversation_id)
