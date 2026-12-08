import base64
import json
import math
import re
from datetime import UTC, datetime
from typing import Annotated, TypedDict

from fastapi import APIRouter, Depends, HTTPException, Request, Response
from pydantic import BaseModel, ConfigDict, Field, SecretStr, ValidationError

from app.auth.dependencies import (
    AuthenticatedContext,
    SessionPair,
    clear_session_cookie,
    invalid_session,
    require_allowed_origin,
    require_authenticated_user,
    require_csrf,
    set_session_cookie,
)
from app.auth.session_store import SESSION_COOKIE_NAME, SessionStore
from app.clients.localhub import NO_STORE, LocalHubClient


router = APIRouter(prefix="/api/v1/auth")

_BEARER_TOKEN_PATTERN = re.compile(r"^[A-Za-z0-9._~+/-]+=*$")


def _extract_bearer_token(request: Request) -> str:
    raw = request.headers.get("authorization", "").strip()
    scheme, separator, token = raw.partition(" ")
    token = token.strip()
    if (
        not separator
        or scheme.lower() != "bearer"
        or not token
        or not _BEARER_TOKEN_PATTERN.fullmatch(token)
    ):
        raise HTTPException(401, "请先登录", headers=NO_STORE)
    return token


def _extract_jwt_expires_at(access_token: str) -> datetime:
    parts = access_token.split(".")
    if len(parts) != 3 or not parts[1]:
        raise HTTPException(401, "登录令牌无效或已过期", headers=NO_STORE)
    payload_b64 = parts[1] + "=" * (-len(parts[1]) % 4)
    try:
        payload = json.loads(base64.urlsafe_b64decode(payload_b64.encode("ascii")).decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        raise HTTPException(401, "登录令牌无效或已过期", headers=NO_STORE) from None
    if not isinstance(payload, dict):
        raise HTTPException(401, "登录令牌无效或已过期", headers=NO_STORE)
    exp = payload.get("exp")
    if isinstance(exp, bool) or not isinstance(exp, (int, float)) or not math.isfinite(exp):
        raise HTTPException(401, "登录令牌无效或已过期", headers=NO_STORE)
    try:
        expires_at = datetime.fromtimestamp(exp, tz=UTC)
    except (OverflowError, OSError, ValueError):
        raise HTTPException(401, "登录令牌无效或已过期", headers=NO_STORE) from None
    if expires_at <= datetime.now(UTC):
        raise HTTPException(401, "登录令牌无效或已过期", headers=NO_STORE)
    return expires_at


class LoginRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", hide_input_in_errors=True)

    email: str = Field(min_length=1)
    password: SecretStr = Field(min_length=1)


class LoginResult(TypedDict):
    userId: str
    displayName: str
    expiresAt: str
    csrfToken: str


class CurrentUserResult(TypedDict):
    id: str
    email: str
    displayName: str
    avatarUrl: str | None
    systemRole: str
    csrfToken: str


@router.post(
    "/login",
    dependencies=[Depends(require_allowed_origin)],
    openapi_extra={
        "requestBody": {
            "required": True,
            "content": {"application/json": {"schema": LoginRequest.model_json_schema()}},
        }
    },
)
async def login(request: Request, response: Response) -> LoginResult:
    content_type = request.headers.get("content-type", "").partition(";")[0].strip().lower()
    if content_type != "application/json":
        raise HTTPException(400, "登录请求须使用 JSON", headers=NO_STORE)
    try:
        credentials = LoginRequest.model_validate_json(await request.body())
    except ValidationError:
        # 手动校验登录体，避免框架默认错误响应回显原始输入。
        raise HTTPException(422, "email 和 password 须为非空字符串", headers=NO_STORE) from None

    client: LocalHubClient = request.app.state.localhub_client
    store: SessionStore = request.app.state.session_store
    user = await client.login(credentials.email, credentials.password.get_secret_value())
    session_id, session = store.create(
        user.access_token, user.expires_at, request.cookies.get(SESSION_COOKIE_NAME)
    )
    set_session_cookie(request, response, session_id, session)
    return LoginResult(
        userId=str(user.user_id),
        displayName=user.display_name,
        expiresAt=session.expires_at.isoformat(),
        csrfToken=session.csrf_token,
    )


@router.post("/session", dependencies=[Depends(require_allowed_origin)])
async def exchange_session(request: Request, response: Response) -> LoginResult:
    if await request.body():
        raise HTTPException(400, "会话桥接请求不支持请求体", headers=NO_STORE)
    access_token = _extract_bearer_token(request)
    client: LocalHubClient = request.app.state.localhub_client
    store: SessionStore = request.app.state.session_store
    user = await client.get_current_user(access_token)
    expires_at = _extract_jwt_expires_at(access_token)
    session_id, session = store.create(
        access_token, expires_at, request.cookies.get(SESSION_COOKIE_NAME)
    )
    set_session_cookie(request, response, session_id, session)
    return LoginResult(
        userId=str(user.id),
        displayName=user.display_name,
        expiresAt=session.expires_at.isoformat(),
        csrfToken=session.csrf_token,
    )


@router.get("/me")
async def me(
    user: Annotated[AuthenticatedContext, Depends(require_authenticated_user)],
) -> CurrentUserResult:
    return CurrentUserResult(
        id=user.user_id,
        email=user.email,
        displayName=user.display_name,
        avatarUrl=user.avatar_url,
        systemRole=user.system_role,
        csrfToken=user.csrf_token,
    )


@router.post("/logout", status_code=204)
async def logout(
    request: Request,
    session_pair: Annotated[SessionPair, Depends(require_csrf)],
) -> Response:
    session_id, session = session_pair
    client: LocalHubClient = request.app.state.localhub_client
    store: SessionStore = request.app.state.session_store
    try:
        await client.logout(session.access_token)
    except HTTPException as error:
        if error.status_code == 401:
            raise invalid_session(request, session_id) from None
        raise

    store.delete(session_id)
    response = Response(status_code=204)
    clear_session_cookie(request, response)
    return response
