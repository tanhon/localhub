from typing import Annotated, TypedDict

from fastapi import APIRouter, Depends, HTTPException, Request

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
