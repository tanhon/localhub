from typing import Annotated, Literal

from fastapi import APIRouter, Depends, HTTPException, Request, Response

from app.auth.dependencies import SessionPair, invalid_session, require_csrf, require_session
from app.clients.localhub import (
    NO_STORE,
    AgentActionSnapshot,
    LocalHubApiError,
    LocalHubClient,
    canonical_action_id,
)


router = APIRouter(prefix="/api/v1/actions")


async def _proxy_action(
    request: Request,
    response: Response,
    action_id: str,
    session_pair: SessionPair,
    operation: Literal["get", "confirm", "reject"],
) -> AgentActionSnapshot:
    if request.url.query or await request.body():
        raise HTTPException(400, "操作接口不接收查询参数或请求体", headers=NO_STORE)

    canonical_id = canonical_action_id(action_id)
    session_id, session = session_pair
    client: LocalHubClient = request.app.state.localhub_client
    execute = {
        "get": client.get_agent_action,
        "confirm": client.confirm_agent_action,
        "reject": client.reject_agent_action,
    }[operation] # 字典分派，相当于if/elif
    
    try:
        action = await execute(session.access_token, canonical_id)
    except LocalHubApiError as error:
        if error.status_code == 401:
            raise invalid_session(request, session_id) from None
        raise

    response.headers.update(NO_STORE)
    return action


# 捕获编码后含斜杠的非法 ID，防止出现代理层路径穿越，统一由 UUID 校验返回 400
@router.get("/{action_id:path}")
async def get_action(
    request: Request,
    response: Response,
    action_id: str,
    session_pair: Annotated[SessionPair, Depends(require_session)],
) -> AgentActionSnapshot:
    return await _proxy_action(request, response, action_id, session_pair, "get")


@router.post("/{action_id:path}/confirm")
async def confirm_action(
    request: Request,
    response: Response,
    action_id: str,
    session_pair: Annotated[SessionPair, Depends(require_csrf)],
) -> AgentActionSnapshot:
    action = await _proxy_action(request, response, action_id, session_pair, "confirm")
    if action["status"] in {"EXECUTING", "UNKNOWN"}:
        response.status_code = 202
    return action


@router.post("/{action_id:path}/reject")
async def reject_action(
    request: Request,
    response: Response,
    action_id: str,
    session_pair: Annotated[SessionPair, Depends(require_csrf)],
) -> AgentActionSnapshot:
    return await _proxy_action(request, response, action_id, session_pair, "reject")
