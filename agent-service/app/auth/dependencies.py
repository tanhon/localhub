import secrets
from dataclasses import dataclass, field
from typing import Annotated

from fastapi import Depends, HTTPException, Request, Response

from app.auth.session_store import SESSION_COOKIE_NAME, AuthSession, SessionStore
from app.clients.localhub import NO_STORE, LocalHubClient
from app.config import Settings


SessionPair = tuple[str, AuthSession]


@dataclass(frozen=True)
class AuthenticatedContext:
    session_id: str = field(repr=False)
    user_id: str
    email: str
    display_name: str
    avatar_url: str | None
    system_role: str
    csrf_token: str = field(repr=False)
    access_token: str = field(repr=False)


def set_session_cookie(
    request: Request, response: Response, session_id: str, session: AuthSession
) -> None:
    response.set_cookie(
        SESSION_COOKIE_NAME,
        session_id,
        httponly=True,
        samesite="strict",
        path="/",
        expires=session.expires_at, # 持久化 Cookie
        secure=request.url.scheme == "https",
    )
    response.headers.update(NO_STORE)


def clear_session_cookie(request: Request, response: Response) -> None:
    response.delete_cookie(
        SESSION_COOKIE_NAME,
        httponly=True,
        samesite="strict",
        path="/",
        secure=request.url.scheme == "https",
    )
    response.headers.update(NO_STORE)

# 会话无效化，先删会话ID，再删Cookie
def invalid_session(request: Request, session_id: str | None) -> HTTPException:
    if session_id is None:
        return HTTPException(401, "请登录", headers=NO_STORE)

    store: SessionStore = request.app.state.session_store
    store.delete(session_id)
    # 依赖抛异常时，FastAPI 用异常的 headers 另建响应。
    response = Response(status_code=204)
    clear_session_cookie(request, response)
    return HTTPException(401, "登录已失效，请重新登录", headers=dict(response.headers))

# 确认Orgin合法性：当前请求资源所在页面的协议和域名
async def require_allowed_origin(request: Request) -> None:
    settings: Settings = request.app.state.settings
    origin = request.headers.get("origin", "").removesuffix("/")
    allowed_origins = {value.removesuffix("/") for value in settings.allowed_origins}
    if not origin or origin == "null" or origin not in allowed_origins:
        raise HTTPException(403, "请求来源不受信任", headers=NO_STORE)

# 读取Cookie查找内存SessionStore
async def require_session(request: Request) -> SessionPair:
    session_id = request.cookies.get(SESSION_COOKIE_NAME)
    if not session_id:
        raise invalid_session(request, None)
    store: SessionStore = request.app.state.session_store
    session = store.get(session_id)
    if session is None:
        raise invalid_session(request, session_id)
    return session_id, session


# 校验csrf令牌
async def require_csrf(
    request: Request,
    session_pair: Annotated[SessionPair, Depends(require_session)],
    _origin: Annotated[None, Depends(require_allowed_origin)], # 用于校验Origin
) -> SessionPair:
    _, session = session_pair
    token = request.headers.get("X-CSRF-Token", "")
    # 比较字节可让非 ASCII 请求头也按令牌不匹配处理。
    if not secrets.compare_digest(token.encode(), session.csrf_token.encode()):
        raise HTTPException(403, "CSRF 令牌无效", headers=NO_STORE)
    return session_pair

# 实时调取Java中的/api/auth/me，确保账号处于正常状态
async def _authenticate(
    request: Request, response: Response, session_pair: SessionPair
) -> AuthenticatedContext:
    session_id, session = session_pair
    client: LocalHubClient = request.app.state.localhub_client
    try:
        user = await client.get_current_user(session.access_token)
    except HTTPException as error:
        if error.status_code == 401:
            raise invalid_session(request, session_id) from None
        raise

    response.headers.update(NO_STORE)
    
    return AuthenticatedContext(
        session_id=session_id,
        user_id=str(user.id),
        email=user.email,
        display_name=user.display_name,
        avatar_url=user.avatar_url,
        system_role=user.system_role,
        csrf_token=session.csrf_token,
        access_token=session.access_token,
    )


# 一般的只读接口(GET)认证
async def require_authenticated_user(
    request: Request,
    response: Response,
    session_pair: Annotated[SessionPair, Depends(require_session)],
) -> AuthenticatedContext:
    return await _authenticate(request, response, session_pair)

# 一般的写接口(POST)认证
async def require_authenticated_write(
    request: Request,
    response: Response,
    session_pair: Annotated[SessionPair, Depends(require_csrf)],
) -> AuthenticatedContext:
    return await _authenticate(request, response, session_pair)
