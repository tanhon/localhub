from typing import TYPE_CHECKING, Any, Literal
from uuid import NAMESPACE_URL, uuid5

from pydantic import Field, ValidationError

from app.clients.localhub import LocalHubApiError, canonical_action_id
from app.tools.read_tools import JAVA_LONG_MAX, ToolArguments, _argument_error, _tool_error

if TYPE_CHECKING:
    from app.agent.state import AgentRuntimeContext, ConfirmationCard


class PrepareActionArguments(ToolArguments):
    action_type: Literal["RESERVE", "JOIN_WAITLIST"] = Field(description="普通预约 RESERVE 或申请候补 JOIN_WAITLIST")
    session_id: int = Field(gt=0, le=JAVA_LONG_MAX, description="已定位的场次 ID，填写正整数")


class ActionStatusArguments(ToolArguments):
    action_id: str = Field(description="确认卡片中的 UUID 操作 ID")


ACTION_TOOLS = {
    "prepare_action": (PrepareActionArguments, "为普通预约或申请候补准备确认卡片。"),
    "get_action_status": (ActionStatusArguments, "按操作 ID 查询当前登录用户的操作状态。"),
}

ACTION_TOOL_DEFINITIONS = [
    {
        "type": "function",
        "function": {"name": name, "description": description, "parameters": model.model_json_schema()},
    }
    for name, (model, description) in ACTION_TOOLS.items()
]


async def execute_action_tool(
    name: str,
    args: dict[str, Any],
    runtime: "AgentRuntimeContext",
    *,
    tool_call_id: str,
    turn_confirmation_card: "ConfirmationCard | None" = None,
) -> dict[str, Any]:
    model, _ = ACTION_TOOLS[name]
    if name == "prepare_action" and turn_confirmation_card is not None:
        return _tool_error(
            "CONFIRMATION_ALREADY_PREPARED", "本轮已生成待确认卡片，请等待用户点击确认或取消。"
        )
    try:
        params = model.model_validate(args)
    except ValidationError as error:
        return _argument_error(model, error)

    client = runtime.localhub_client
    try:
        if isinstance(params, PrepareActionArguments):
            # 同一工具调用从检查点重放时，Java 使用相同请求 ID 返回原操作
            request_id = str(uuid5(NAMESPACE_URL, f"localhub:prepare:{runtime.conversation_id}:{tool_call_id}"))
            
            data = await client.prepare_agent_action(
                runtime.access_token,
                prepare_request_id=request_id,
                action_type=params.action_type,
                session_id=params.session_id,
            )
        else:
            action_id = canonical_action_id(params.action_id)
            data = await client.get_agent_action(runtime.access_token, action_id)
    except LocalHubApiError as error:
        if error.status_code == 400:
            return _tool_error("INVALID_TOOL_ARGUMENTS", error.detail)
        if error.status_code == 404:
            return _tool_error("ACTION_NOT_FOUND", error.detail)
        if error.status_code == 409 and name == "prepare_action":
            return _tool_error("ACTION_PREPARE_REJECTED", error.detail)
        raise
    return {"data": data}
