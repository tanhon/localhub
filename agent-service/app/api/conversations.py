import asyncio
import json
from collections.abc import AsyncGenerator, Iterable, Mapping
from contextlib import suppress
from dataclasses import replace
from time import perf_counter
from typing import Annotated, Any, TypeGuard, TypedDict
from uuid import uuid4

import anyio
from fastapi import APIRouter, Depends, HTTPException, Request, Response
from fastapi.responses import StreamingResponse
from langchain_core.messages import HumanMessage
from langsmith import tracing_context
from pydantic import BaseModel, ConfigDict, StringConstraints, ValidationError
from starlette.types import Receive, Scope, Send

from app.agent.graph import AgentModelError
from app.agent.state import ActivityCard, AgentRuntimeContext, Citation, ConfirmationCard, RecentActionSummary, Stage
from app.agent.title_generator import fallback_conversation_title, generate_conversation_title
from app.agent.trace import TraceCollector, resolve_turn_error_category
from app.auth.dependencies import (
    AuthenticatedContext,
    require_authenticated_user,
    require_authenticated_write,
)
from app.clients.localhub import AgentActionSnapshot, LocalHubApiError, NO_STORE, canonical_action_id
from app.storage.conversations import ConversationDetail, ConversationStore, ConversationSummary
from app.tools.read_tools import JAVA_LONG_MAX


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
    include_traces = user.system_role == "ADMIN"
    conversation = await store.get_conversation_detail(
        conversation_id, user.user_id, include_traces=include_traces
    )
    if conversation is None:
        raise HTTPException(404, "会话不存在", headers=NO_STORE)
    return conversation


@router.delete("/{conversation_id}", status_code=204)
async def delete_conversation(
    conversation_id: str,
    request: Request,
    user: Annotated[AuthenticatedContext, Depends(require_authenticated_write)],
    store: Annotated[ConversationStore, Depends(get_conversation_store)],
) -> Response:
    if not await store.owns_conversation(conversation_id, user.user_id):
        raise HTTPException(404, "会话不存在", headers=NO_STORE)
    active: set[str] = request.app.state.active_conversations
    if conversation_id in active:
        raise HTTPException(409, "此会话正在生成回复，请先停止后再删除", headers=NO_STORE)
    deleted = await store.soft_delete_conversation(conversation_id, user.user_id)
    if not deleted:
        raise HTTPException(404, "会话不存在", headers=NO_STORE)
    return Response(status_code=204, headers=NO_STORE)


class MessageRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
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

ACTION_TYPE_LABELS = {
    "RESERVE": "预约场次",
    "JOIN_WAITLIST": "申请候补",
    "CANCEL_RESERVATION": "取消预约",
    "CANCEL_WAITLIST": "取消候补",
}
ACTION_STATUS_LABELS = {
    "PENDING": "待确认",
    "EXECUTING": "处理中",
    "UNKNOWN": "结果待核实",
    "SUCCEEDED": "操作已执行成功",
    "REJECTED": "已放弃",
    "FAILED": "执行未成功",
    "EXPIRED": "已过期",
}
RECENT_ACTION_SYNC_TIMEOUT_SECONDS = 1.5


def _valid_business_id(value: object) -> TypeGuard[str]:
    return (
        isinstance(value, str) and 0 < len(value) <= 19
        and value.isascii() and value.isdecimal() and value[0] != "0"
        and int(value) <= JAVA_LONG_MAX
    )


def _recent_action_summary(action_id: str, snapshot: AgentActionSnapshot) -> RecentActionSummary | None:
    action_type = ACTION_TYPE_LABELS.get(snapshot.get("actionType", ""))
    status = ACTION_STATUS_LABELS.get(snapshot.get("status", ""))
    session_id = snapshot.get("sessionId")
    if snapshot.get("actionId") != action_id or not action_type or not status or not _valid_business_id(session_id):
        return None
    summary = RecentActionSummary(actionTypeLabel=action_type, statusLabel=status, sessionId=session_id)
    result = snapshot.get("result") or {}
    for record_id in (result.get("reservationOrderId"), result.get("waitlistEntryId")):
        if _valid_business_id(record_id):
            summary["recordId"] = record_id
            break
    return summary


def _expired_action_error(
    tasks: Iterable[asyncio.Task[AgentActionSnapshot]],
) -> LocalHubApiError | None:
    for task in tasks:
        if task.done() and not task.cancelled():
            error = task.exception()
            if isinstance(error, LocalHubApiError) and error.status_code == 401:
                return error
    return None


async def _sync_recent_actions(
    request: Request, store: ConversationStore, user: AuthenticatedContext, conversation_id: str
) -> tuple[tuple[RecentActionSummary, ...], bool]:
    action_ids = await store.list_recent_action_ids(conversation_id, user.user_id, limit=3)
    if not action_ids:
        return (), False

    client = request.app.state.localhub_client
    loop = asyncio.get_running_loop()
    deadline = loop.time() + RECENT_ACTION_SYNC_TIMEOUT_SECONDS
    tasks: dict[asyncio.Task[AgentActionSnapshot], str] = {}
    summaries: dict[str, RecentActionSummary] = {}
    incomplete = False
    failure: Exception | None = None
    outcomes: list[AgentActionSnapshot | BaseException] = []
    try:
        for action_id in action_ids:
            try:
                canonical_id = canonical_action_id(action_id)
            except LocalHubApiError:
                incomplete = True
                continue
            task = asyncio.create_task(client.get_agent_action(user.access_token, canonical_id))
            tasks[task] = canonical_id

        pending = set(tasks)
        while pending:
            remaining = deadline - loop.time()
            if remaining <= 0:
                incomplete = True
                break
            done, pending = await asyncio.wait(
                pending, timeout=remaining, return_when=asyncio.FIRST_COMPLETED
            )
            if not done:
                incomplete = True
                break
            if _expired_action_error(done) is not None:
                break
            for task in done:
                try:
                    snapshot = task.result()
                except LocalHubApiError:
                    incomplete = True
                    continue
                summary = _recent_action_summary(tasks[task], snapshot)
                if summary is None:
                    incomplete = True
                else:
                    summaries[tasks[task]] = summary
    except Exception as error:
        failure = error
    finally:
        for task in tasks:
            if not task.done():
                task.cancel()
        try:
            if tasks:
                cleanup = asyncio.gather(*tasks, return_exceptions=True)
                try:
                    outcomes = await asyncio.shield(cleanup)
                except asyncio.CancelledError:
                    await cleanup
                    raise
        finally:
            # 客户端断开时也要处理已经收到的 401，否则旧会话仍可继续发请求。
            expired_error = _expired_action_error(tasks)
            if expired_error is not None:
                request.app.state.session_store.delete(user.session_id)

    if expired_error is not None:
        raise expired_error
    if failure is not None:
        raise failure
    for outcome in outcomes:
        if isinstance(outcome, Exception) and not isinstance(outcome, LocalHubApiError):
            raise outcome
    return tuple(summaries[action_id] for action_id in action_ids if action_id in summaries), incomplete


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
    run_id = str(uuid4())
    message_id = str(uuid4())
    meta = _event("meta", {
        "conversationId": conversation_id, "runId": run_id, "messageId": message_id,
    })
    is_admin = user.system_role == "ADMIN"
    trace_collector = TraceCollector(run_id, conversation_id)
    meta_sent = False
    should_generate_title = False
    title_task: asyncio.Task[str] | None = None

    async def resolve_title_task(*, wait_seconds: float) -> str:
        if title_task is None:
            return fallback_conversation_title(content)
        try:
            if wait_seconds > 0:
                async with asyncio.timeout(wait_seconds):
                    return await title_task
            if title_task.done() and not title_task.cancelled():
                return title_task.result()
        except BaseException:
            pass
        if not title_task.done():
            title_task.cancel()
            with anyio.CancelScope(shield=True), suppress(BaseException):
                await title_task
        return fallback_conversation_title(content)

    try:
        should_generate_title = await store.needs_initial_title(conversation_id, user.user_id)
        user_message = await store.append_message(conversation_id, user.user_id, "user", content)
        trace_collector.user_message_id = user_message["messageId"]
        meta_sent = True
        if should_generate_title:
            title_task = asyncio.create_task(
                generate_conversation_title(
                    content,
                    request.app.state.settings,
                    title_model=getattr(request.app.state, "title_model", None),
                )
            )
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

        pending_action_ids: list[str] = []
        recorded_action_ids: set[str] = set()

        def emit_confirmation_card(card: ConfirmationCard) -> None:
            action_id = card.get("actionId")
            if isinstance(action_id, str) and action_id.strip():
                pending_action_ids.append(action_id)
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
            trace_collector=trace_collector,
        )

        async def run_graph() -> dict:
            try:
                sync_started = perf_counter()
                try:
                    recent_actions, incomplete = await _sync_recent_actions(request, store, user, conversation_id)
                except (Exception, asyncio.CancelledError):
                    trace_collector.record_node("sync_recent_actions", sync_started, status="error")
                    raise
                if recent_actions or incomplete:
                    trace_collector.record_node(
                        "sync_recent_actions", sync_started, status="degraded" if incomplete else "ok"
                    )
                turn_runtime = replace(runtime, recent_actions=recent_actions, recent_actions_incomplete=incomplete)
                # 禁用本轮 LangSmith 跟踪，避免额外发送个人查询和异常详情。
                try:
                    with tracing_context(enabled=False, parent=False):
                        return await request.app.state.agent_graph.ainvoke(
                            {"messages": [HumanMessage(content=content)]},
                            {"configurable": {"thread_id": conversation_id, "runtime": turn_runtime}},
                            durability="sync",  # 开始准备操作前，先保存包含工具调用 ID 的检查点
                        )
                except HTTPException as error:
                    if error.status_code == 401:
                        request.app.state.session_store.delete(user.session_id)
                    raise
            finally:
                runtime.rule_snapshot_pin.release()
                # None 通知 SSE 消费端，图已结束，可以取结果或异常
                events.put_nowait(None)

        async def flush_pending_action_refs() -> None:
            while pending_action_ids:
                action_id = pending_action_ids.pop(0)
                if action_id in recorded_action_ids:
                    continue
                await store.record_action_ref(
                    conversation_id, user.user_id, action_id, message_id=message_id
                )
                recorded_action_ids.add(action_id)

        task = asyncio.create_task(run_graph())
        try:
            while True:
                event = await events.get()
                await flush_pending_action_refs()
                if event is None:
                    break
                yield event
            result = await task # 取回最终答案
            await flush_pending_action_refs()
        finally:
            if not task.done():
                task.cancel() # 发生停止信号
                with anyio.CancelScope(shield=True), suppress(asyncio.CancelledError):
                    await task
            elif not task.cancelled():
                # 如果任务中途因失败而结束，仍取出后台任务携带的异常，避免它落入事件循环日志
                task.exception()

        turn_card = result.get("turn_confirmation_card")
        if isinstance(turn_card, Mapping):
            turn_action_id = turn_card.get("actionId")
            if isinstance(turn_action_id, str) and turn_action_id not in recorded_action_ids:
                await store.record_action_ref(
                    conversation_id, user.user_id, turn_action_id, message_id=message_id
                )
                recorded_action_ids.add(turn_action_id)

        # 先落库助手回复与脱敏 Trace，再向浏览器流式输出答案并发送终态事件
        answer = result["final_answer"]
        error_category, error_code, degraded = resolve_turn_error_category(result, trace_collector)
        turn_trace = trace_collector.build(
            message_id=message_id,
            status=result["finish_reason"],
            degraded=degraded,
            error_category=error_category,
            error_code=error_code,
        )
        await store.append_message(
            conversation_id,
            user.user_id,
            "assistant",
            answer,
            message_id=message_id,
            trace=turn_trace,
        )
        for start in range(0, len(answer), 32):
            yield _event("text_delta", {"delta": answer[start:start + 32]})
        if should_generate_title:
            with suppress(Exception):
                generated_title = await resolve_title_task(wait_seconds=2.0)
                saved_title = await store.set_title_if_empty(
                    conversation_id, user.user_id, generated_title
                )
                if saved_title:
                    yield _event("title", {"conversationId": conversation_id, "title": saved_title})
        if is_admin:
            yield _event("trace", turn_trace)
        yield _event("done", {"messageId": message_id, "finishReason": result["finish_reason"]})
    
    except Exception as error:
        if should_generate_title and meta_sent:
            with suppress(Exception):
                fallback_title = await resolve_title_task(wait_seconds=0.0)
                await store.set_title_if_empty(conversation_id, user.user_id, fallback_title)
        stream_err = _stream_error(error)
        err_category = (
            "UPSTREAM_ERROR"
            if stream_err["code"] in {
                "SESSION_EXPIRED",
                "LOCALHUB_BAD_RESPONSE",
                "LOCALHUB_UNAVAILABLE",
                "LOCALHUB_TIMEOUT",
            }
            else "MODEL_ERROR"
        )
        err_trace = trace_collector.build(
            message_id=None,
            status="error",
            degraded=False,
            error_category=err_category,
            error_code=stream_err["code"],
        )
        if meta_sent:
            with suppress(Exception):
                await store.record_trace(conversation_id, user.user_id, err_trace)
        if not meta_sent:
            yield meta
        if is_admin:
            yield _event("trace", err_trace)
        yield _event("error", stream_err)
    finally:
        if title_task is not None:
            if not title_task.done():
                title_task.cancel()
                with anyio.CancelScope(shield=True), suppress(BaseException):
                    await title_task
            elif not title_task.cancelled():
                with suppress(BaseException):
                    title_task.exception()


@router.post(
    "/{conversation_id}/messages/stream",
    status_code=200,
    response_class=ConversationStreamResponse,
    openapi_extra={
        "requestBody": {
            "required": True,
            "content": {"application/json": {"schema": MessageRequest.model_json_schema()}},
        }
    },
)
async def stream_conversation_message(
    conversation_id: str,
    request: Request,
    user: Annotated[AuthenticatedContext, Depends(require_authenticated_write)],
    store: Annotated[ConversationStore, Depends(get_conversation_store)],
) -> ConversationStreamResponse:
    try:
        body = MessageRequest.model_validate_json(await request.body())
    except ValidationError:
        raise HTTPException(422, "消息内容须为非空字符串", headers=NO_STORE) from None

    if not await store.owns_conversation(conversation_id, user.user_id):
        raise HTTPException(404, "会话不存在", headers=NO_STORE)

    active: set[str] = request.app.state.active_conversations
    if conversation_id in active:
        raise HTTPException(409, "此会话已有消息正在处理", headers=NO_STORE)
    if any(secret in body.content for secret in (user.access_token, user.csrf_token, user.session_id)):
        raise HTTPException(422, "请从消息中移除登录凭据", headers=NO_STORE)

    # 检查与加入之间没有 await，同一 worker 内不会被其他请求插入
    active.add(conversation_id)
    events = _stream_message(request, store, user, conversation_id, body.content)
    return ConversationStreamResponse(events, active, conversation_id)
