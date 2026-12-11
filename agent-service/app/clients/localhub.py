from datetime import datetime
from typing import Annotated, Literal, TypedDict
from unicodedata import category
from uuid import UUID

import httpx
from fastapi import HTTPException
from pydantic import AfterValidator, AwareDatetime, BaseModel, ConfigDict, Field, ValidationError, with_config


class JavaLoginData(BaseModel):
    model_config = ConfigDict(strict=True, hide_input_in_errors=True)

    access_token: str = Field(
        alias="accessToken", repr=False, exclude=True, pattern=r"^[A-Za-z0-9._~+/-]+=*$"
    )
    token_type: Literal["Bearer"] = Field(alias="tokenType")
    expires_at: AwareDatetime = Field(alias="expiresAt")
    user_id: int = Field(alias="userId")
    display_name: str = Field(alias="displayName")


class JavaCurrentUser(BaseModel):
    model_config = ConfigDict(strict=True, hide_input_in_errors=True)

    id: int
    email: str
    display_name: str = Field(alias="displayName")
    avatar_url: str | None = Field(alias="avatarUrl")
    system_role: str = Field(alias="systemRole")


class JavaResponse[T](BaseModel):
    model_config = ConfigDict(strict=True, hide_input_in_errors=True)

    # 对应 Java 的 ApiResponse<T>，这里只读取 data
    data: T


@with_config(ConfigDict(strict=True, extra="allow"))
class JavaRecord(TypedDict):
    # 客户端保留 Java 返回的字段，工具再按用途裁剪

    id: int


class JavaActivity(JavaRecord):
    title: str


class JavaActivitySession(JavaRecord):
    # Java 的 LocalDateTime 是上海本地时间字符串，保留原值
    startTime: str
    endTime: str
    remainingCapacity: int | None


class JavaActivityDetail(JavaActivity):
    sessions: list[JavaActivitySession]

@with_config(ConfigDict(strict=True))
class JavaPage[T](TypedDict):
    total: int
    totalPages: int
    pageNum: int
    pageSize: int
    records: list[T]


class JavaNotificationPage(JavaPage[JavaRecord]):
    unreadCount: int


type PrepareActionType = Literal[
    "RESERVE", "JOIN_WAITLIST", "CANCEL_RESERVATION", "CANCEL_WAITLIST"
]
type AgentActionType = Literal[
    "RESERVE", "JOIN_WAITLIST", "CANCEL_RESERVATION", "CANCEL_WAITLIST"
]
type AgentActionStatus = Literal[
    "PENDING", "SUCCEEDED", "FAILED", "REJECTED", "EXPIRED", "EXECUTING", "UNKNOWN"
]


def _validate_utc_timestamp(value: str) -> str:
    datetime.fromisoformat(value)
    return value


type UtcTimestamp = Annotated[
    str,
    Field(pattern=r"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,9})?(Z|\+00:00)$"),
    AfterValidator(_validate_utc_timestamp),
]


class _JavaActionModel(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid", hide_input_in_errors=True)


class JavaAgentActionCard(_JavaActionModel):
    activityId: int
    activityTitle: str
    venueName: str
    startsAt: UtcTimestamp
    endsAt: UtcTimestamp
    remainingCapacitySnapshot: int
    summary: str


class JavaAgentActionResult(_JavaActionModel):
    reservationOrderId: int | None
    waitlistEntryId: int | None


class JavaAgentActionError(_JavaActionModel):
    code: str
    message: str


class JavaAgentAction(_JavaActionModel):
    actionId: str
    actionType: AgentActionType
    sessionId: int
    targetId: int | None
    status: AgentActionStatus
    expiresAt: UtcTimestamp
    confirmedAt: UtcTimestamp | None
    createdAt: UtcTimestamp
    card: JavaAgentActionCard
    result: JavaAgentActionResult | None
    error: JavaAgentActionError | None


class AgentActionCardSnapshot(TypedDict):
    activityId: str
    activityTitle: str
    venueName: str
    startsAt: str
    endsAt: str
    remainingCapacitySnapshot: int
    summary: str


class AgentActionResultSnapshot(TypedDict):
    reservationOrderId: str | None
    waitlistEntryId: str | None


class AgentActionErrorSnapshot(TypedDict):
    code: str
    message: str


class AgentActionSnapshot(TypedDict):
    actionId: str
    actionType: AgentActionType
    sessionId: str
    targetId: str | None
    status: AgentActionStatus
    expiresAt: str
    confirmedAt: str | None
    createdAt: str
    card: AgentActionCardSnapshot
    result: AgentActionResultSnapshot | None
    error: AgentActionErrorSnapshot | None


def to_public_action_snapshot(action: JavaAgentAction) -> AgentActionSnapshot:
    card = action.card
    result = action.result
    error = action.error
    return {
        "actionId": action.actionId,
        "actionType": action.actionType,
        "sessionId": str(action.sessionId),
        "targetId": str(action.targetId) if action.targetId is not None else None,
        "status": action.status,
        "expiresAt": action.expiresAt,
        "confirmedAt": action.confirmedAt,
        "createdAt": action.createdAt,
        "card": {
            "activityId": str(card.activityId),
            "activityTitle": card.activityTitle,
            "venueName": card.venueName,
            "startsAt": card.startsAt,
            "endsAt": card.endsAt,
            "remainingCapacitySnapshot": card.remainingCapacitySnapshot,
            "summary": card.summary,
        },
        "result": {
            "reservationOrderId": str(result.reservationOrderId) if result.reservationOrderId is not None else None,
            "waitlistEntryId": str(result.waitlistEntryId) if result.waitlistEntryId is not None else None,
        } if result is not None else None,
        "error": {"code": error.code, "message": error.message} if error is not None else None,
    }


NO_STORE = {"Cache-Control": "no-store"}
UPSTREAM_ERRORS = {
    400: "LocalHub 未接受请求参数",
    401: "登录凭据无效或登录已失效",
    404: "未找到该活动，请确认活动 ID 或重新搜索",
    502: "LocalHub 响应异常",
    503: "LocalHub 暂不可用",
    504: "LocalHub 请求超时",
}


class LocalHubApiError(HTTPException):
    def __init__(self, status_code: int, detail: str | None = None) -> None:
        super().__init__(
            status_code, UPSTREAM_ERRORS[status_code] if detail is None else detail, headers=NO_STORE
        )


ACTION_BUSINESS_ERRORS = {
    400: "操作请求参数不合法",
    404: "操作记录不存在",
    409: "当前操作状态不允许此操作",
}


class _JavaBusinessError(BaseModel):
    model_config = ConfigDict(strict=True, hide_input_in_errors=True)

    code: int
    message: str


def _action_error_detail(response: httpx.Response, access_token: str | None) -> str:
    fallback = ACTION_BUSINESS_ERRORS[response.status_code]
    try:
        error = _JavaBusinessError.model_validate_json(response.content)
    except ValidationError:
        return fallback
    if error.code != response.status_code:
        return fallback
    message = "".join(char for char in error.message if category(char) not in {"Cc", "Cf", "Cs"}).strip()
    if not message or (access_token and access_token in message):
        return fallback
    return message[:200]


# 严格校验操作ID的格式，标准UUID36位
def canonical_action_id(action_id: str) -> str:
    try:
        canonical = str(UUID(action_id))
        if canonical == action_id.lower():
            return canonical
    except ValueError:
        pass
    raise LocalHubApiError(400, detail="操作ID格式不正确")


# 解析响应体
def _read_data[T](response: httpx.Response, envelope: type[JavaResponse[T]]) -> T:
    try:
        return envelope.model_validate_json(response.content).data
    except ValidationError:
        raise LocalHubApiError(502) from None


class LocalHubClient:
    def __init__(self, client: httpx.AsyncClient) -> None:
        self._client = client

    async def login(self, email: str, password: str) -> JavaLoginData:
        response = await self._request(
            "POST", "/api/auth/login", payload={"email": email, "password": password}
        )
        return _read_data(response, JavaResponse[JavaLoginData])

    async def get_current_user(self, access_token: str) -> JavaCurrentUser:
        response = await self._request("GET", "/api/auth/me", access_token=access_token)
        return _read_data(response, JavaResponse[JavaCurrentUser])

    async def logout(self, access_token: str) -> None:
        await self._request("POST", "/api/auth/logout", access_token=access_token)

    async def list_categories(self) -> list[JavaRecord]:
        response = await self._request("GET", "/api/categories")
        return _read_data(response, JavaResponse[list[JavaRecord]])

    async def search_activities(
        self,
        keyword: str | None = None,
        category_id: int | None = None,
        city: str | None = None,
        district: str | None = None,
        begin_date: str | None = None,
        end_date: str | None = None,
        page_num: int = 1,
        page_size: int = 6,
    ) -> JavaPage[JavaActivity]:
        response = await self._request(
            "GET",
            "/api/activities",
            params={
                "keyword": keyword,
                "categoryId": category_id,
                "city": city,
                "district": district,
                "beginDate": begin_date,
                "endDate": end_date,
                "pageNum": page_num,
                "pageSize": page_size,
            },
        )
        return _read_data(response, JavaResponse[JavaPage[JavaActivity]])

    async def get_activity_detail(self, activity_id: int) -> JavaActivityDetail:
        response = await self._request("GET", f"/api/activities/{activity_id}", allow_not_found=True)
        return _read_data(response, JavaResponse[JavaActivityDetail])

    async def list_my_reservations(
        self, access_token: str, status: str | None = None, page_num: int = 1, page_size: int = 10
    ) -> JavaPage[JavaRecord]:
        response = await self._request(
            "GET", "/api/reservations",
            access_token=access_token,
            params={"status": status, "pageNum": page_num, "pageSize": page_size},
        )
        return _read_data(response, JavaResponse[JavaPage[JavaRecord]])

    async def list_my_waitlists(
        self, access_token: str, status: str | None = None, page_num: int = 1, page_size: int = 10
    ) -> JavaPage[JavaRecord]:
        response = await self._request(
            "GET", "/api/waitlists",
            access_token=access_token,
            params={"status": status, "pageNum": page_num, "pageSize": page_size},
        )
        return _read_data(response, JavaResponse[JavaPage[JavaRecord]])

    async def list_my_notifications(
        self,
        access_token: str,
        is_read: Literal[0, 1] | None = None,
        page_num: int = 1,
        page_size: int = 10,
    ) -> JavaNotificationPage:
        response = await self._request(
            "GET", "/api/notifications",
            access_token=access_token,
            params={"isRead": is_read, "pageNum": page_num, "pageSize": page_size},
        )
        page = _read_data(response, JavaResponse[JavaPage[JavaRecord]])
        unread_response = await self._request(
            "GET", "/api/notifications/unread-count", access_token=access_token
        )
        unread_count = _read_data(unread_response, JavaResponse[int])
        return {**page, "unreadCount": unread_count}

    async def prepare_agent_action(
        self,
        access_token: str,
        *,
        prepare_request_id: str,
        action_type: PrepareActionType,
        session_id: int,
        target_id: int | None = None,
    ) -> AgentActionSnapshot:
        payload: dict[str, str | int] = {
            "prepareRequestId": prepare_request_id,
            "actionType": action_type,
            "sessionId": session_id,
        }
        if target_id is not None:
            payload["targetId"] = target_id
        return await self._action_request(
            "POST", "/api/agent-actions", access_token,
            payload=payload,
        )

    async def get_agent_action(self, access_token: str, action_id: str) -> AgentActionSnapshot:
        return await self._action_request(
            "GET", f"/api/agent-actions/{canonical_action_id(action_id)}", access_token
        )

    async def confirm_agent_action(self, access_token: str, action_id: str) -> AgentActionSnapshot:
        return await self._action_request(
            "POST", f"/api/agent-actions/{canonical_action_id(action_id)}/confirm", access_token,
            allow_accepted=True,
        )

    async def reject_agent_action(self, access_token: str, action_id: str) -> AgentActionSnapshot:
        return await self._action_request(
            "POST", f"/api/agent-actions/{canonical_action_id(action_id)}/reject", access_token
        )

    async def _action_request(
        self,
        method: Literal["GET", "POST"],
        path: str,
        access_token: str,
        *,
        payload: dict[str, str | int] | None = None,
        allow_accepted: bool = False,
    ) -> AgentActionSnapshot:
        response = await self._request(
            method, path, access_token=access_token, payload=payload, action_request=True,
            allow_accepted=allow_accepted,
        )
        action = _read_data(response, JavaResponse[JavaAgentAction])
        if allow_accepted:
            expected_statuses = (
                {"EXECUTING", "UNKNOWN"} if response.status_code == 202 else {"SUCCEEDED", "FAILED"}
            )
            if action.status not in expected_statuses:
                raise LocalHubApiError(502)
        return to_public_action_snapshot(action)

    async def _request(
        self,
        method: Literal["GET", "POST"],
        path: str,
        *,
        access_token: str | None = None,
        payload: dict[str, str | int] | None = None,
        params: dict[str, str | int | None] | None = None,
        allow_not_found: bool = False,
        action_request: bool = False,
        allow_accepted: bool = False,
    ) -> httpx.Response:
        headers = {"Authorization": f"Bearer {access_token}"} if access_token is not None else None
        
        # 省略未提供的筛选值，保留 isRead=0 这样的有效参数
        query = {key: value for key, value in (params or {}).items() if value is not None}
        
        # 拒绝重定向，确保个人查询的 Bearer 只用于固定的 Java API。
        try:
            response = await self._client.request(
                method, path, json=payload, headers=headers, params=query, follow_redirects=False
            )
        except httpx.TimeoutException:
            raise LocalHubApiError(504) from None
        except httpx.HTTPError:
            raise LocalHubApiError(502) from None

        status = response.status_code
        if status == 200 or (allow_accepted and status == 202):
            return response
        if action_request and status in ACTION_BUSINESS_ERRORS:
            raise LocalHubApiError(status, detail=_action_error_detail(response, access_token))
        
        # 只使用固定错误文案，上游响应体可能含凭据
        if status in {400, 401, 503, 504} or (status == 404 and allow_not_found):
            raise LocalHubApiError(status)
        raise LocalHubApiError(502)
