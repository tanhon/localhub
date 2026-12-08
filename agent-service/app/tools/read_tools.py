from collections.abc import Mapping
from datetime import date
from typing import TYPE_CHECKING, Any, Literal, Self

from pydantic import BaseModel, ConfigDict, Field, ValidationError, field_validator, model_validator

from app.clients.localhub import JavaPage, JavaRecord, LocalHubApiError

if TYPE_CHECKING:
    from app.agent.state import AgentRuntimeContext


JAVA_INTEGER_MAX = 2**31 - 1
JAVA_LONG_MAX = 2**63 - 1
ISO_DATE_PATTERN = r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$"


# 工具参数父类
class ToolArguments(BaseModel):
    # 包括身份字段在内的额外参数一律拒绝，校验错误也不回显参数值
    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)

# 继承 ToolArguments 的配置，可以覆盖，可以新增
class PageArguments(ToolArguments):
    page_num: int = Field(1, ge=1, le=JAVA_INTEGER_MAX, description="页码，从 1 开始")

# 搜索活动工具参数
class SearchActivitiesArguments(PageArguments):
    keyword: str | None = Field(None, max_length=100, description="标题或简介中的关键词，最多 100 字符")
    category_id: int | None = Field(None, gt=0, le=JAVA_LONG_MAX, description="分类 ID，填写正整数")
    city: str | None = Field(None, max_length=50, description="城市名称，最多 50 字符")
    district: str | None = Field(None, max_length=50, description="区县名称，最多 50 字符")
    begin_date: str | None = Field(None, pattern=ISO_DATE_PATTERN, description="场次开始日期下限，格式 YYYY-MM-DD")
    end_date: str | None = Field(None, pattern=ISO_DATE_PATTERN, description="场次开始日期上限，格式 YYYY-MM-DD")
    page_size: int = Field(6, ge=1, le=10, description="每页活动数，范围 1–10")

    @field_validator("begin_date", "end_date")
    @classmethod
    def validate_date(cls, value: str | None) -> str | None:
        if value is None:
            return None
        # 格式由正则约束，日历解析再检查闰年和每月天数。
        try:
            date.fromisoformat(value)
        except ValueError:
            raise ValueError("日期必须是有效的 YYYY-MM-DD") from None
        return value

    @model_validator(mode="after")
    def validate_date_range(self) -> Self:
        if self.begin_date and self.end_date and self.end_date < self.begin_date:
            raise ValueError("结束日期不能早于开始日期")
        return self


# 获取活动细节参数
class ActivityDetailArguments(ToolArguments):
    activity_id: int = Field(gt=0, le=JAVA_LONG_MAX, description="活动 ID，填写正整数")


# 展示个人相关信息参数 
class PersonalPageArguments(PageArguments):
    page_size: int = Field(10, ge=1, le=100, description="每页记录数，范围 1–100")


# 预约状态参数
class MyReservationsArguments(PersonalPageArguments):
    status: Literal["CONFIRMED", "CANCELLED", "COMPLETED"] | None = Field(
        None, description="预约状态，可选 CONFIRMED、CANCELLED、COMPLETED"
    )

# 候补状态参数
class MyWaitlistsArguments(PersonalPageArguments):
    status: Literal["WAITING", "SUCCESS", "FAILED", "CANCELLED", "EXPIRED"] | None = Field(
        None, description="候补状态，可选 WAITING、SUCCESS、FAILED、CANCELLED、EXPIRED"
    )

# 通知状态参数
class MyNotificationsArguments(PersonalPageArguments):
    is_read: Literal[0, 1] | None = Field(None, description="填写整数 0 查询未读，1 查询已读，省略则查全部")

    # 先检查类型，再由 Literal 检查取值
    @field_validator("is_read", mode="before")
    @classmethod
    def validate_read_flag(cls, value: Any) -> Any:
        if value is not None and type(value) is not int:
            raise ValueError("已读状态必须填整数 0 或 1")
        return value


# 可用工具集
_TOOLS: dict[str, tuple[type[ToolArguments], str]] = {
    "list_categories": (ToolArguments, "列出 LocalHub 的公开活动分类。"),
    "search_activities": (SearchActivitiesArguments, "按关键字、地点、日期或分类查找公开活动。"),
    "get_activity_detail": (ActivityDetailArguments, "按活动 ID 查询详情、当前可见场次和余量。"),
    "list_my_reservations": (MyReservationsArguments, "查询当前登录用户的预约记录。"),
    "list_my_waitlists": (MyWaitlistsArguments, "查询当前登录用户的候补记录。"),
    "list_my_notifications": (MyNotificationsArguments, "查询当前登录用户的通知和未读总数。"),
}

# bind_tools 使用这份工具声明，真正执行时仍在服务端重新校验
TOOL_DEFINITIONS = [
    {
        "type": "function",
        "function": {"name": name, "description": description, "parameters": model.model_json_schema()},
    }
    for name, (model, description) in _TOOLS.items()
]

# 各类信息字段
_ACTIVITY_FIELDS = (
    "id", "title", "summary", "categoryId", "categoryName", "venueId", "venueName", "city", "district", "address",
)
_SESSION_FIELDS = (
    "id", "startTime", "endTime", "bookingStartTime", "bookingEndTime", "locationDetail", "capacity",
    "remainingCapacity",
)
_BOOKING_FIELDS = ("id", "sessionId", "activityId", "activityTitle", "venueName", "startTime", "endTime", "status")
_NOTIFICATION_FIELDS = (
    "id", "type", "title", "content", "bizType", "bizId", "isRead", "readAt", "createdAt", "occurredAt",
)

# 把后端返回的 json 进一步校验，返回校验后的结果
def _select_fields(record: Mapping[str, Any], fields: tuple[str, ...]) -> dict[str, Any]:
    result = {}
    for key in fields:
        if key not in record:
            continue # 不在合法信息字段内的跳过
        value = record[key]
        if value is None:
            result[key] = None 
        elif key == "id" or key.endswith("Id"):
            if type(value) is not int:
                raise LocalHubApiError(502)
            result[key] = str(value) # 防止精度丢失
        elif isinstance(value, str):
            result[key] = value[:400] + "…" if len(value) > 400 else value # 长文本截断
        elif isinstance(value, (int, bool)):
            result[key] = value
        else:
            raise LocalHubApiError(502)
    return result


def _select_page[T: JavaRecord](page: JavaPage[T], fields: tuple[str, ...]) -> dict[str, Any]:
    return {**page, "records": [_select_fields(record, fields) for record in page["records"]]}


def _tool_error(code: str, message: str) -> dict[str, Any]:
    return {"error": {"code": code, "message": message}}


def _argument_error(model: type[ToolArguments], error: ValidationError) -> dict[str, Any]:
    issue = error.errors(include_input=False, include_context=False, include_url=False)[0] # 关掉原始输入回显、内部上下文和官网链接
    field_name = next(iter(issue["loc"]), None) # 取出出错位置的信息
    field = model.model_fields.get(field_name) if isinstance(field_name, str) else None
    if field_name is None and issue["type"] == "value_error":
        raw_msg = str(issue.get("msg", "")).removeprefix("Value error, ").strip()
        message = raw_msg or "请检查参数组合是否满足约束条件。"
    elif field is not None:
        message = f"请检查参数 {field_name}：{field.description}。"
    else:
        message = "请只传入工具定义中的参数。"
    return _tool_error("INVALID_TOOL_ARGUMENTS", message)


# 使用只读工具
async def execute_read_tool(name: str, args: dict[str, Any], runtime: "AgentRuntimeContext") -> dict[str, Any]:
    spec = _TOOLS.get(name)
    if spec is None:
        return _tool_error("UNKNOWN_TOOL", "该工具不可用，请从已注册的工具中选择。")
    
    model, _ = spec
    try:
        params = model.model_validate(args).model_dump()
    except ValidationError as error:
        return _argument_error(model, error)

    client = runtime.localhub_client
    try:
        if name == "list_categories":
            categories = await client.list_categories()
            data = [_select_fields(item, ("id", "name", "sortOrder")) for item in categories]
        elif name == "search_activities":
            page = await client.search_activities(**params)
            data = _select_page(page, _ACTIVITY_FIELDS + ("nextSessionStartTime",))
        elif name == "get_activity_detail":
            detail = await client.get_activity_detail(**params)
            data = _select_fields(detail, _ACTIVITY_FIELDS + ("description", "contactPhone"))
            data["sessions"] = [_select_fields(session, _SESSION_FIELDS) for session in detail["sessions"]]
        elif name == "list_my_reservations":
            page = await client.list_my_reservations(runtime.access_token, **params)
            data = _select_page(page, _BOOKING_FIELDS + ("reservedAt", "cancelledAt"))
        elif name == "list_my_waitlists":
            page = await client.list_my_waitlists(runtime.access_token, **params)
            data = _select_page(page, _BOOKING_FIELDS + (
                "joinedAt", "processedAt", "reservationOrderId", "failureReason", "statusHint",
            ))
        elif name == "list_my_notifications":
            notifications = await client.list_my_notifications(runtime.access_token, **params)
            data = _select_page(notifications, _NOTIFICATION_FIELDS)
        else:
            raise AssertionError("已注册的只读工具缺少执行分支")
    except LocalHubApiError as error:
        if error.status_code == 404:
            return _tool_error("ACTIVITY_NOT_FOUND", error.detail)
        if error.status_code == 400:
            return _tool_error("INVALID_TOOL_ARGUMENTS", error.detail)
        # 登录失效、超时等错误交给 SSE 中止本轮
        raise
    return {"data": data}
