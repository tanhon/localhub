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
