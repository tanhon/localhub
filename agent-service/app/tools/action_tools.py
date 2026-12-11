from typing import TYPE_CHECKING, Any, Literal
from uuid import NAMESPACE_URL, uuid5

from pydantic import Field, ValidationError, model_validator

from app.clients.localhub import LocalHubApiError, canonical_action_id
from app.tools.read_tools import JAVA_LONG_MAX, ToolArguments, _argument_error, _tool_error

if TYPE_CHECKING:
    from app.agent.state import AgentRuntimeContext, ConfirmationCard


class PrepareActionArguments(ToolArguments):
    action_type: Literal["RESERVE", "JOIN_WAITLIST", "CANCEL_RESERVATION", "CANCEL_WAITLIST"] = Field(
        description="普通预约 RESERVE、申请候补 JOIN_WAITLIST、取消预约 CANCEL_RESERVATION 或取消候补 CANCEL_WAITLIST"
    )
    session_id: int = Field(gt=0, le=JAVA_LONG_MAX, description="已定位的场次 ID，填写正整数")
    target_id: int | None = Field(
        default=None,
        gt=0,
        le=JAVA_LONG_MAX,
        description="取消预约时填写预约单 ID，取消候补时填写候补记录 ID；普通预约或申请候补时不要填写",
    )

    @model_validator(mode="after")
    def validate_target_id_by_type(self) -> "PrepareActionArguments":
        is_cancel = self.action_type in ("CANCEL_RESERVATION", "CANCEL_WAITLIST")
        if is_cancel and self.target_id is None:
            raise ValueError("取消操作必须提供目标记录 ID")
        if not is_cancel and self.target_id is not None:
            raise ValueError("预约或候补操作不需要目标记录 ID")
        return self


class ActionStatusArguments(ToolArguments):
    action_id: str = Field(description="确认卡片中的 UUID 操作 ID")


ACTION_TOOLS = {
    "prepare_action": (PrepareActionArguments, "为普通预约、申请候补、取消预约或取消候补准备确认卡片。"),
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
    verified_reservations: tuple[dict[str, str], ...] | None = None,
    verified_waitlists: tuple[dict[str, str], ...] | None = None,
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
            verified, action_label, record_name, query_tool = {
                "CANCEL_RESERVATION": (verified_reservations, "取消预约", "预约单", "list_my_reservations"),
                "CANCEL_WAITLIST": (verified_waitlists, "取消候补", "候补记录", "list_my_waitlists"),
            }.get(params.action_type, (None, "", "", ""))
            target = {"targetId": str(params.target_id), "sessionId": str(params.session_id)}
            if verified is not None and target not in verified:
                return _tool_error(
                    "VERIFICATION_REQUIRED",
                    f"准备{action_label}前，必须先在本轮调用 {query_tool} "
                    f"核实该{record_name}当前仍为有效可取消状态，并匹配正确的 session_id 与 target_id。",
                )
            # 同一工具调用从检查点重放时，Java 使用相同请求 ID 返回原操作
            request_id = str(uuid5(NAMESPACE_URL, f"localhub:prepare:{runtime.conversation_id}:{tool_call_id}"))
            
            data = await client.prepare_agent_action(
                runtime.access_token,
                prepare_request_id=request_id,
                action_type=params.action_type,
                session_id=params.session_id,
                target_id=params.target_id,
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
