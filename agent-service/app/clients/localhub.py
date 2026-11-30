from typing import Literal, TypedDict

import httpx
from fastapi import HTTPException
from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, ValidationError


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

    # 对应 Java 的 ApiResponse<T>，这里只读取 data。
    data: T


class JavaRecord(TypedDict):
    # 客户端保留 Java 返回的字段，工具再按用途裁剪。
    __pydantic_config__ = ConfigDict(strict=True, extra="allow")

    id: int


class JavaActivity(JavaRecord):
    title: str


class JavaActivitySession(JavaRecord):
    # Java 的 LocalDateTime 是上海本地时间字符串，保留原值。
    startTime: str
    endTime: str
    remainingCapacity: int | None


class JavaActivityDetail(JavaActivity):
    sessions: list[JavaActivitySession]


class JavaPage[T](TypedDict):
    __pydantic_config__ = ConfigDict(strict=True)

    total: int
    totalPages: int
    pageNum: int
    pageSize: int
    records: list[T]


class JavaNotificationPage(JavaPage[JavaRecord]):
    unreadCount: int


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
    def __init__(self, status_code: int) -> None:
        super().__init__(status_code, UPSTREAM_ERRORS[status_code], headers=NO_STORE)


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

    async def _request(
        self,
        method: Literal["GET", "POST"],
        path: str,
        *,
        access_token: str | None = None,
        payload: dict[str, str] | None = None,
        params: dict[str, str | int | None] | None = None,
        allow_not_found: bool = False,
    ) -> httpx.Response:
        headers = {"Authorization": f"Bearer {access_token}"} if access_token is not None else None
        # 省略未提供的筛选值，保留 isRead=0 这样的有效参数。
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

        if response.status_code == 200:
            return response
        # 只使用固定错误文案，上游响应体可能含凭据。
        status = response.status_code
        if status in {400, 401, 503, 504} or (status == 404 and allow_not_found):
            raise LocalHubApiError(status)
        raise LocalHubApiError(502)
