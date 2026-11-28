import os
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Annotated
from uuid import UUID, uuid4

import aiosqlite
import httpx
from fastapi import Depends, FastAPI, HTTPException, Request, status
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import BaseModel, Field

from _25_activity_conversation_api import ChatResponse, run_conversation
from _26_activity_persistent_conversation_api import open_conversation_graph


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncIterator[None]:
    default_path = Path(__file__).with_name("owned_activity_conversations.sqlite3")
    database_path = os.getenv("LOCALHUB_LEARNING_OWNED_DB", str(default_path))
    async with (
        open_conversation_graph(app, database_path),
        aiosqlite.connect(database_path, autocommit=True) as owner_db,
    ):
        async with owner_db.execute("""
            CREATE TABLE IF NOT EXISTS conversation_owners (
                conversation_id TEXT PRIMARY KEY NOT NULL,
                owner_user_id INTEGER NOT NULL
            )
        """):
            pass
        app.state.owner_db = owner_db
        yield


bearer = HTTPBearer(auto_error=False)


async def current_user_id(
    credentials: Annotated[HTTPAuthorizationCredentials | None, Depends(bearer)],
) -> int:
    if credentials is None:
        raise HTTPException(status.HTTP_401_UNAUTHORIZED, "请先登录。", headers={"WWW-Authenticate": "Bearer"})

    return await user_id_for_token(credentials.credentials)


async def user_id_for_token(access_token: str) -> int:
    try:
        async with httpx.AsyncClient(base_url="http://127.0.0.1:8080", timeout=5.0, trust_env=False) as client:
            response = await client.get(
                "/api/auth/me",
                headers={"Authorization": f"Bearer {access_token}"},
            )
        if response.status_code == status.HTTP_401_UNAUTHORIZED:
            raise HTTPException(
                status.HTTP_401_UNAUTHORIZED, "请重新登录。", headers={"WWW-Authenticate": "Bearer"}
            )
        response.raise_for_status()
    except httpx.TimeoutException as exc:
        raise HTTPException(status.HTTP_504_GATEWAY_TIMEOUT, "Java 登录校验超时。") from exc
    except httpx.HTTPError as exc:
        raise HTTPException(status.HTTP_502_BAD_GATEWAY, "Java 登录校验失败。") from exc

    return int(response.json()["data"]["id"])


CurrentUserId = Annotated[int, Depends(current_user_id)]


class ConversationResponse(BaseModel):
    conversation_id: UUID


class OwnedChatRequest(BaseModel):
    conversation_id: UUID
    message: str = Field(min_length=3)


app = FastAPI(title="LocalHub 会话归属练习", lifespan=lifespan)


@app.post("/conversations", status_code=status.HTTP_201_CREATED)
async def create_conversation(request: Request, user_id: CurrentUserId) -> ConversationResponse:
    conversation_id = uuid4()
    db: aiosqlite.Connection = request.app.state.owner_db
    async with db.execute(
        "INSERT INTO conversation_owners (conversation_id, owner_user_id) VALUES (?, ?)",
        (str(conversation_id), user_id),
    ):
        pass
    return ConversationResponse(conversation_id=conversation_id)


@app.post("/chat")
async def chat(request: OwnedChatRequest, http_request: Request, user_id: CurrentUserId) -> ChatResponse:
    db: aiosqlite.Connection = http_request.app.state.owner_db
    async with db.execute(
        "SELECT 1 FROM conversation_owners WHERE conversation_id = ? AND owner_user_id = ?",
        (str(request.conversation_id), user_id),
    ) as cursor:
        owned = await cursor.fetchone()
    if owned is None:
        raise HTTPException(status.HTTP_404_NOT_FOUND, "会话不存在。")

    return await run_conversation(request.message, request.conversation_id, http_request.app)

