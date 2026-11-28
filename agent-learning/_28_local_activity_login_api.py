import os
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from datetime import datetime
from secrets import token_urlsafe
from typing import Annotated, Literal

import httpx
from fastapi import Depends, FastAPI, HTTPException, Request, Response, status
from fastapi.middleware.trustedhost import TrustedHostMiddleware
from pydantic import BaseModel

from _27_activity_owned_conversation_api import (
    ChatResponse,
    ConversationResponse,
    OwnedChatRequest,
    chat,
    create_conversation,
    lifespan,
    user_id_for_token,
)


COOKIE_NAME = "localhub_learning_session"


class LoginRequest(BaseModel):
    profile: Literal["user_a", "user_b", "admin"] = "user_a"


@asynccontextmanager
async def local_lifespan(app: FastAPI) -> AsyncIterator[None]:
    async with lifespan(app):
        app.state.login_tokens = {}
        yield


def require_local_request(request: Request) -> None:
    origin = request.headers.get("origin")
    if request.client is None or request.client.host != "127.0.0.1":
        raise HTTPException(status.HTTP_403_FORBIDDEN, "此练习仅接受本机请求。")
    if origin is not None and origin != str(request.base_url).rstrip("/"):
        raise HTTPException(status.HTTP_403_FORBIDDEN, "请从此服务的 Swagger 发起请求。")


async def cookie_user_id(request: Request) -> int:
    session_id = request.cookies.get(COOKIE_NAME, "")
    login_tokens: dict[str, str] = request.app.state.login_tokens
    access_token = login_tokens.get(session_id)
    if access_token is None:
        raise HTTPException(status.HTTP_401_UNAUTHORIZED, "请先调用 /login 登录。")

    try:
        return await user_id_for_token(access_token)
    except HTTPException as exc:
        if exc.status_code == status.HTTP_401_UNAUTHORIZED:
            login_tokens.pop(session_id, None)
        raise


CurrentCookieUserId = Annotated[int, Depends(cookie_user_id)]


app = FastAPI(title="LocalHub 本地登录练习", lifespan=local_lifespan, dependencies=[Depends(require_local_request)])
app.add_middleware(TrustedHostMiddleware, allowed_hosts=["127.0.0.1"])


@app.post("/login")
async def login(request: Request, response: Response, body: LoginRequest | None = None) -> dict:
    profile = body.profile if body is not None else "user_a"
    prefix = f"LOCALHUB_{profile.upper()}"
    email = os.getenv(f"{prefix}_EMAIL")
    password = os.getenv(f"{prefix}_PASSWORD")
    if not email or not password:
        raise HTTPException(status.HTTP_503_SERVICE_UNAVAILABLE, "该本地账号的邮箱或密码未配置。")

    try:
        async with httpx.AsyncClient(base_url="http://127.0.0.1:8080", timeout=5.0, trust_env=False) as client:
            java_login = await client.post("/api/auth/login", json={"email": email, "password": password})
        if java_login.status_code == status.HTTP_401_UNAUTHORIZED:
            raise HTTPException(status.HTTP_401_UNAUTHORIZED, "本地账号登录失败，请检查账号配置。")
        java_login.raise_for_status()
    except httpx.TimeoutException as exc:
        raise HTTPException(status.HTTP_504_GATEWAY_TIMEOUT, "Java 登录接口响应超时。") from exc
    except httpx.HTTPError as exc:
        raise HTTPException(status.HTTP_502_BAD_GATEWAY, "Java 登录接口请求失败。") from exc

    login_data = java_login.json()["data"]
    expires_at = datetime.fromisoformat(login_data["expiresAt"])
    login_tokens: dict[str, str] = request.app.state.login_tokens
    login_tokens.pop(request.cookies.get(COOKIE_NAME, ""), None)
    session_id = token_urlsafe(32)
    login_tokens[session_id] = login_data["accessToken"]
    response.headers["Cache-Control"] = "no-store"
    response.set_cookie(COOKIE_NAME, session_id, expires=expires_at, httponly=True, samesite="strict")
    return {"profile": profile, "user_id": login_data["userId"], "expires_at": login_data["expiresAt"]}


@app.post("/conversations", status_code=status.HTTP_201_CREATED)
async def start_conversation(request: Request, user_id: CurrentCookieUserId) -> ConversationResponse:
    return await create_conversation(request, user_id)


@app.post("/chat")
async def continue_conversation(request: OwnedChatRequest, http_request: Request, user_id: CurrentCookieUserId) -> ChatResponse:
    return await chat(request, http_request, user_id)
