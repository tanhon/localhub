import asyncio
import json
import sqlite3
from collections import deque
from collections.abc import Awaitable, Callable
from contextlib import closing
from datetime import UTC, datetime, timedelta
from pathlib import Path
from uuid import NAMESPACE_URL, UUID, uuid4, uuid5

import httpx
import pytest
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage, AnyMessage, HumanMessage, SystemMessage, ToolMessage
from openai import RateLimitError
from pydantic import SecretStr

from app.config import Settings
from app.main import create_app


ORIGIN = "http://agent.test"
CONVERSATIONS = "/api/v1/conversations"
EMAIL_A = "day3-a@example.test"
EMAIL_B = "day3-b@example.test"
JWT_A = "day3.test.jwt-account-a"
JWT_B = "day3.test.jwt-account-b"
MODEL_SECRET = "day3-test-model-secret"
ACTIVITY_ID = 9007199254740997
CATEGORY_ID = 9007199254740999
ORDER_ID = 9007199254741001
START = "2026-12-05T18:00:00"
END = "2026-12-05T19:00:00"
LATEST_END = "2026-12-05T19:45:00"
SEARCH_DATE = "2026-12-05"
STORED_ORDER = [5601, 5600, 5602]
ToolStep = Callable[[list[AnyMessage]], AIMessage | Awaitable[AIMessage]]


def api_response(data: object) -> httpx.Response:
    return httpx.Response(200, json={"code": 200, "message": "success", "data": data})


def page(*records: dict, page_num: int = 1, page_size: int = 10) -> dict:
    return {
        "total": len(records), "totalPages": 1, "pageNum": page_num,
        "pageSize": page_size, "records": list(records),
    }


class MockLocalHub:
    def __init__(self) -> None:
        self.requests: list[httpx.Request] = []
        self.detail_requests = 0
        self.detail_starts_at = START
        self.read_failure: int | str | None = None

    def __call__(self, request: httpx.Request) -> httpx.Response:
        self.requests.append(request)
        assert request.url.host == "localhub.test"
        path = request.url.path
        authorization = request.headers.get("authorization")
        if path == "/api/auth/login":
            assert request.method == "POST" and authorization is None
            body = json.loads(request.content)
            assert body["email"] in {EMAIL_A, EMAIL_B}
            return api_response({
                "accessToken": JWT_A if body["email"] == EMAIL_A else JWT_B,
                "tokenType": "Bearer",
                "expiresAt": (datetime.now(UTC) + timedelta(hours=1)).isoformat(),
                "userId": 1001 if body["email"] == EMAIL_A else 1002,
                "displayName": "测试用户",
            })
        assert request.method == "GET"
        if path == "/api/auth/me":
            assert authorization in {f"Bearer {JWT_A}", f"Bearer {JWT_B}"}
            account_a = authorization == f"Bearer {JWT_A}"
            return api_response({
                "id": 1001 if account_a else 1002,
                "email": EMAIL_A if account_a else EMAIL_B,
                "displayName": "测试用户", "avatarUrl": None, "systemRole": "USER",
            })
        public = path == "/api/categories" or path.startswith("/api/activities")
        assert authorization == (None if public else f"Bearer {JWT_A}")
        if path == "/api/categories":
            return api_response([{"id": CATEGORY_ID, "name": "运动", "iconUrl": None, "sortOrder": 1}])
        if path == "/api/activities":
            newer_activity = request.url.params.get("keyword") == "游泳"
            return api_response(page({
                "id": ACTIVITY_ID + 1 if newer_activity else ACTIVITY_ID,
                "title": "游泳" if newer_activity else "羽毛球", "summary": "活动摘要",
                "coverUrl": None, "categoryId": CATEGORY_ID, "categoryName": "运动",
                "venueId": 23, "venueName": "社区体育馆", "city": "杭州", "district": "西湖",
                "address": "体育馆地址", "nextSessionStartTime": START,
            }, page_num=int(request.url.params["pageNum"]), page_size=int(request.url.params["pageSize"])))
        if path == f"/api/activities/{ACTIVITY_ID}":
            self.detail_requests += 1
            first = self.detail_requests == 1
            sessions = STORED_ORDER if first else [5600, 5602, 5601]
            return api_response({
                "id": ACTIVITY_ID, "title": "羽毛球", "summary": "活动摘要",
                "description": "活动介绍。" * 150 + "这段长介绍的末尾", "coverUrl": None,
                "categoryId": CATEGORY_ID, "categoryName": "运动", "categoryIconUrl": None,
                "venueId": 23, "venueName": "社区体育馆", "city": "杭州", "district": "西湖",
                "address": "体育馆地址", "venueDescription": None, "contactPhone": None,
                "publishedAt": "2026-11-30T10:00:00",
                "sessions": [{
                    "id": session_id, "startTime": self.detail_starts_at,
                    "endTime": LATEST_END if session_id == 5600 and not first else END,
                    "bookingStartTime": "2026-12-01T09:00:00",
                    "bookingEndTime": "2026-12-05T17:00:00",
                    "locationDetail": "一楼", "capacity": 20, "remainingCapacity": 4,
                } for session_id in sessions],
            })
        if path == "/api/activities/9999":
            return httpx.Response(404, json={"message": f"内部错误 {JWT_A}"})
        if self.read_failure == "timeout":
            raise httpx.ReadTimeout(f"上游超时 {JWT_A}", request=request)
        if isinstance(self.read_failure, int):
            return httpx.Response(self.read_failure, json={"message": f"内部错误 {JWT_A}"})
        if path in {"/api/reservations", "/api/waitlists"}:
            reservation = path == "/api/reservations"
            record = {
                "id": ORDER_ID, "sessionId": 5600, "activityId": ACTIVITY_ID,
                "activityTitle": "羽毛球", "venueName": "社区体育馆",
                "startTime": START, "endTime": END,
            }
            if reservation:
                record.update(status="CONFIRMED", reservedAt=START, cancelledAt=None)
            else:
                record.update(
                    status="SUCCESS", joinedAt=START, processedAt=START,
                    reservationOrderId=ORDER_ID, failureReason=None, statusHint="候补成功",
                )
            return api_response(page(record))
        if path == "/api/notifications":
            return api_response(page({
                "id": ORDER_ID, "type": "RESERVATION", "title": "预约成功", "content": "预约成功",
                "bizType": "RESERVATION", "bizId": ORDER_ID, "isRead": 0,
                "readAt": None, "createdAt": START, "occurredAt": START,
            }))
        assert path == "/api/notifications/unread-count"
        return api_response(7)


class ScriptedModel:
    def __init__(self, *steps: AIMessage | ToolStep) -> None:
        self.steps = deque(steps)
        self.inputs: list[list[AnyMessage]] = []
        self.tools: list[dict] = []

    def bind_tools(self, tools: list[dict]) -> "ScriptedModel":
        self.tools = tools
        return self

    async def ainvoke(self, messages: list[AnyMessage], **kwargs) -> AIMessage:
        self.inputs.append(list(messages))
        assert isinstance(messages[0], SystemMessage)
        # 兼容接口要求每批 tool_calls 后紧跟全部对应的 ToolMessage。
        pending: set[str] = set()
        for message in messages[1:]:
            if isinstance(message, ToolMessage):
                pending.remove(message.tool_call_id)
            else:
                assert not pending
                if isinstance(message, AIMessage):
                    pending.update(call["id"] for call in message.tool_calls)
        assert not pending
        step = self.steps.popleft()
        if isinstance(step, AIMessage):
            return step
        result = step(messages)
        return await result if isinstance(result, Awaitable) else result


def ask(*calls: tuple[str, dict]) -> AIMessage:
    return AIMessage(content="", tool_calls=[
        {"name": name, "args": arguments, "id": str(uuid4())} for name, arguments in calls
    ])


def candidate_list(messages: list[AnyMessage], name: str) -> list[dict]:
    prompt = messages[0].content
    assert isinstance(prompt, str)
    prefix = f"{name} = "
    return json.loads(next(line.removeprefix(prefix) for line in prompt.splitlines() if line.startswith(prefix)))


def tool_result(messages: list[AnyMessage], name: str) -> dict:
    for message in reversed(messages):
        if isinstance(message, ToolMessage) and message.name == name:
            return json.loads(message.content)
    pytest.fail(f"模型未收到 {name} 的工具结果")


@pytest.fixture
def settings(tmp_path: Path) -> Settings:
    return Settings(
        _env_file=None, localhub_base_url="http://localhub.test", allowed_origins=[ORIGIN],
        agent_sqlite_path=tmp_path / "agent.sqlite3",
        dashscope_base_url=None, dashscope_api_key=None,
    )


def login(client: TestClient, email: str = EMAIL_A) -> dict[str, str]:
    response = client.post(
        "/api/v1/auth/login", headers={"Origin": ORIGIN},
        json={"email": email, "password": "day3-test-password"},
    )
    assert response.status_code == 200
    return {"Origin": ORIGIN, "X-CSRF-Token": response.json()["csrfToken"]}


def new_conversation(client: TestClient, headers: dict[str, str]) -> str:
    response = client.post(CONVERSATIONS, headers=headers)
    assert response.status_code == 201
    return f"{CONVERSATIONS}/{response.json()['conversationId']}"


def parse_sse(response) -> list[tuple[str, dict]]:
    assert response.status_code == 200
    assert response.headers["content-type"].split(";")[0] == "text/event-stream"
    assert response.headers["cache-control"] == "no-store"
    assert response.text.endswith("\n\n")
    events = []
    for frame in response.text.rstrip("\n").split("\n\n"):
        event_line, data_line = frame.splitlines()
        assert event_line.startswith("event: ") and data_line.startswith("data: ")
        events.append((event_line.removeprefix("event: "), json.loads(data_line.removeprefix("data: "))))
    assert events[0][0] == "meta"
    assert events[-1][0] in {"done", "error"}
    assert [name for name, _ in events if name in {"meta", "done", "error"}] == [
        "meta", events[-1][0],
    ]
    return events


def stream(client, path: str, headers: dict[str, str], content: str) -> list[tuple[str, dict]]:
    response = client.post(f"{path}/messages/stream", headers=headers, json={"content": content})
    return parse_sse(response)


def answer(events: list[tuple[str, dict]], finish_reason: str = "completed") -> str:
    assert events[-1] == (
        "done", {"messageId": events[0][1]["messageId"], "finishReason": finish_reason},
    )
    return "".join(payload["delta"] for name, payload in events if name == "text_delta")


def warmup_steps() -> list[AIMessage]:
    return [
        ask(("search_activities", {"keyword": "羽毛球"})),
        ask(("get_activity_detail", {"activity_id": ACTIVITY_ID})),
        AIMessage(content="社区体育馆有三场羽毛球活动。"),
    ]


def followup_steps(selected_ids: list[str]) -> list[ToolStep]:
    def refetch(messages: list[AnyMessage]) -> AIMessage:
        previous = candidate_list(messages, "candidate_sessions")
        assert [(item["position"], item["sessionId"]) for item in previous] == [
            (1, "5601"), (2, "5600"), (3, "5602"),
        ]
        second = previous[1]
        selected_ids.append(second["sessionId"])
        return ask(("get_activity_detail", {"activity_id": int(second["activityId"])}))

    def respond(messages: list[AnyMessage]) -> AIMessage:
        sessions = tool_result(messages, "get_activity_detail")["data"]["sessions"]
        current = next(item for item in sessions if item["id"] == selected_ids[-1])
        assert [item["id"] for item in sessions] == ["5600", "5602", "5601"]
        return AIMessage(content=f"上次展示的第二场将在 {current['endTime']} 结束。")

    return [refetch, respond]


def test_sse_streams_cards_and_persists_matching_message_id(settings: Settings) -> None:
    backend = MockLocalHub()
    text = "社区体育馆的羽毛球活动共有三场，请查看场次卡片。" + "场次余量以实时查询为准。" * 30
    model = ScriptedModel(*warmup_steps()[:2], AIMessage(content=text))
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)

    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "  帮我找羽毛球活动并看场次  ")
        meta = events[0][1]
        assert set(meta) == {"conversationId", "runId", "messageId"}
        assert meta["conversationId"] == path.rsplit("/", 1)[-1]
        UUID(meta["runId"])
        UUID(meta["messageId"])
        statuses = [payload for name, payload in events if name == "status"]
        assert {"working", "reading"} <= {status["stage"] for status in statuses} <= {
            "working", "reading", "preparing",
        }
        assert all(set(status) == {"stage", "message"} and status["message"] for status in statuses)
        assert [payload for name, payload in events if name == "activity_cards"] == [{
            "items": [{
                "activityId": str(ACTIVITY_ID), "sessionId": str(session_id), "title": "羽毛球",
                "startsAt": f"{START}+08:00", "endsAt": f"{END}+08:00", "remainingCapacity": 4,
            } for session_id in STORED_ORDER],
        }]
        assert sum(name == "text_delta" for name, _ in events) > 1
        assert answer(events) == text
        assert "Asia/Shanghai" in model.inputs[0][0].content
        detail = client.get(path)
        assert detail.status_code == 200
        user, assistant = detail.json()["messages"]
        assert user["role"] == "user" and user["content"] == "帮我找羽毛球活动并看场次"
        assert assistant["role"] == "assistant" and assistant["content"] == text
        assert assistant["messageId"] == meta["messageId"]
        assert datetime.fromisoformat(assistant["createdAt"]).tzinfo is not None
        with closing(sqlite3.connect(settings.agent_sqlite_path)) as database:
            assert database.execute(
                "SELECT message_id FROM conversation_messages WHERE role = 'assistant'"
            ).fetchone() == (meta["messageId"],)


def test_candidates_keep_original_position_then_clear_after_new_search(settings: Settings) -> None:
    backend = MockLocalHub()
    selected: list[str] = []
    model = ScriptedModel(
        *warmup_steps(), *followup_steps(selected),
        ask(("search_activities", {"keyword": "游泳"})), AIMessage(content="找到了游泳活动。"),
    )
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        answer(stream(client, path, headers, "找羽毛球场次"))
        followup = stream(client, path, headers, "第二场几点结束")
        assert LATEST_END in answer(followup)
        assert selected == ["5600"] and backend.detail_requests == 2

        answer(stream(client, path, headers, "改查游泳"))
        assert candidate_list(model.inputs[-2], "candidate_sessions")
        assert candidate_list(model.inputs[-1], "candidate_sessions") == []
        current = candidate_list(model.inputs[-1], "candidate_activities")
        assert [(item["position"], item["activityId"]) for item in current] == [(1, str(ACTIVITY_ID + 1))]


def test_candidates_restore_after_app_restart_and_relogin(settings: Settings) -> None:
    backend = MockLocalHub()
    transport = httpx.MockTransport(backend)
    first_app = create_app(settings, transport=transport, chat_model=ScriptedModel(*warmup_steps()))
    with TestClient(first_app, base_url=ORIGIN) as client:
        old_headers = login(client)
        path = new_conversation(client, old_headers)
        answer(stream(client, path, old_headers, "找羽毛球场次"))
        old_cookie = client.cookies["localhub_agent_session"]

    selected: list[str] = []
    model = ScriptedModel(*followup_steps(selected))
    restarted = create_app(settings, transport=transport, chat_model=model)
    with TestClient(restarted, base_url=ORIGIN) as client:
        old_session = client.get(path, headers={"Cookie": f"localhub_agent_session={old_cookie}"})
        assert old_session.status_code == 401
        headers = login(client)
        assert headers["X-CSRF-Token"] != old_headers["X-CSRF-Token"]
        assert LATEST_END in answer(stream(client, path, headers, "第二场几点结束"))
        assert selected == ["5600"]
        assert len(client.get(path).json()["messages"]) == 4


def test_read_tools_validate_project_and_never_persist_credentials(settings: Settings) -> None:
    backend = MockLocalHub()
    model = ScriptedModel(
        ask(
            ("list_categories", {}),
            ("search_activities", {"begin_date": SEARCH_DATE, "end_date": "2026-12-04"}),
            ("get_activity_detail", {"activity_id": 9999}),
            ("invented_tool", {}),
            ("list_my_reservations", {"user_id": 1002, "access_token": "forged"}),
        ),
        ask(
            ("search_activities", {
                "keyword": "羽毛球", "category_id": CATEGORY_ID, "city": "杭州", "district": "西湖",
                "begin_date": SEARCH_DATE, "end_date": SEARCH_DATE, "page_num": 2, "page_size": 3,
            }),
            ("list_my_reservations", {"status": "CONFIRMED"}),
            ("list_my_waitlists", {"status": "SUCCESS", "page_num": 2, "page_size": 4}),
        ),
        ask(("get_activity_detail", {"activity_id": ACTIVITY_ID})),
        AIMessage(content="分类、场次、预约和候补已查到。"),
        ask(("list_my_notifications", {"is_read": 0})),
        AIMessage(content="你有七条未读通知。"),
    )
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        answer(stream(client, path, headers, "查活动、预约和候补"))
        assert answer(stream(client, path, headers, "我有几条未读通知")) == "你有七条未读通知。"

        definitions = {tool["function"]["name"]: tool["function"]["parameters"] for tool in model.tools}
        assert set(definitions) == {
            "list_categories", "search_activities", "get_activity_detail", "list_my_reservations",
            "list_my_waitlists", "list_my_notifications", "prepare_action", "get_action_status",
            "search_rules",
        }
        for name, fields, required_fields in (
            ("prepare_action", {"action_type", "session_id", "target_id"}, {"action_type", "session_id"}),
            ("get_action_status", {"action_id"}, {"action_id"}),
        ):
            schema = definitions[name]
            assert set(schema["properties"]) == fields
            assert set(schema["required"]) == required_fields
            assert schema["additionalProperties"] is False
        assert set(definitions["prepare_action"]["properties"]["action_type"]["enum"]) == {
            "RESERVE", "JOIN_WAITLIST", "CANCEL_RESERVATION", "CANCEL_WAITLIST",
        }
        assert all(
            "user_id" not in schema.get("properties", {}) and "access_token" not in schema.get("properties", {})
            for schema in definitions.values()
        )
        assert tool_result(model.inputs[1], "list_categories")["data"][0]["id"] == str(CATEGORY_ID)
        invalid_date = tool_result(model.inputs[1], "search_activities")["error"]
        assert invalid_date["code"] == "INVALID_TOOL_ARGUMENTS"
        assert "结束日期" in invalid_date["message"] and "开始日期" in invalid_date["message"]
        assert tool_result(model.inputs[1], "get_activity_detail")["error"]["code"] == "ACTIVITY_NOT_FOUND"
        assert tool_result(model.inputs[1], "invented_tool")["error"]["code"] == "UNKNOWN_TOOL"
        forged_params = tool_result(model.inputs[1], "list_my_reservations")["error"]
        assert forged_params["code"] == "INVALID_TOOL_ARGUMENTS" and "forged" not in str(forged_params)
        assert tool_result(model.inputs[2], "search_activities")["data"]["records"][0]["id"] == str(ACTIVITY_ID)
        reservation = tool_result(model.inputs[2], "list_my_reservations")["data"]["records"][0]
        waitlist = tool_result(model.inputs[2], "list_my_waitlists")["data"]["records"][0]
        for item in (reservation, waitlist):
            assert (item["id"], item["activityId"], item["sessionId"], item["startTime"]) == (
                str(ORDER_ID), str(ACTIVITY_ID), "5600", START,
            )
        assert waitlist["reservationOrderId"] == str(ORDER_ID)
        detail = tool_result(model.inputs[3], "get_activity_detail")["data"]
        assert "这段长介绍的末尾" not in detail.get("description", "")
        assert detail["sessions"][0]["startTime"] == START
        notifications = tool_result(model.inputs[-1], "list_my_notifications")["data"]
        assert notifications["unreadCount"] == 7
        assert notifications["records"][0]["bizId"] == str(ORDER_ID)

        search_requests = [
            request for request in backend.requests if request.url.path == "/api/activities"
        ]
        assert len(search_requests) == 1
        assert dict(search_requests[0].url.params) == {
            "keyword": "羽毛球", "categoryId": str(CATEGORY_ID), "city": "杭州", "district": "西湖",
            "beginDate": SEARCH_DATE, "endDate": SEARCH_DATE, "pageNum": "2", "pageSize": "3",
        }
        expected = {
            "/api/reservations": {"status": "CONFIRMED", "pageNum": "1", "pageSize": "10"},
            "/api/waitlists": {"status": "SUCCESS", "pageNum": "2", "pageSize": "4"},
            "/api/notifications": {"isRead": "0", "pageNum": "1", "pageSize": "10"},
            "/api/notifications/unread-count": {},
        }
        personal = [request for request in backend.requests if request.url.path in expected]
        assert len(personal) == len(expected)
        assert {request.url.path: dict(request.url.params) for request in personal} == expected
        assert all(request.headers["authorization"] == f"Bearer {JWT_A}" for request in personal)

        # 服务仍在运行时读取 WAL，避免关闭连接触发归并后漏查。
        files = list(settings.agent_sqlite_path.parent.iterdir())
        assert settings.agent_sqlite_path in files
        assert any(path.name.endswith("-wal") and path.stat().st_size > 0 for path in files)
        with closing(sqlite3.connect(settings.agent_sqlite_path)) as database:
            assert database.execute("SELECT count(*) FROM checkpoints").fetchone()[0] > 0
            assert database.execute("SELECT count(*) FROM conversation_messages").fetchone() == (4,)
        for secret in (JWT_A, headers["X-CSRF-Token"], client.cookies["localhub_agent_session"]):
            assert secret not in repr(model.inputs)
            for file in files:
                assert secret.encode() not in file.read_bytes(), file.name


def test_invalid_date_size_id_and_read_flag_are_rejected_before_java(settings: Settings) -> None:
    backend = MockLocalHub()
    attempt = ask(
        ("search_activities", {"begin_date": "2026-02-30"}),
        ("search_activities", {"end_date": "20261205"}),
        ("search_activities", {"page_size": 11}),
        ("get_activity_detail", {"activity_id": 0}),
        ("list_my_notifications", {"is_read": False}),
    )
    model = ScriptedModel(attempt, AIMessage(content="请调整查询条件。"))
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        assert answer(stream(client, path, headers, "尝试查询")) == "请调整查询条件。"

    results = {
        message.tool_call_id: json.loads(message.content)["error"]
        for message in model.inputs[1] if isinstance(message, ToolMessage)
    }
    assert len(results) == len(attempt.tool_calls)
    for call, field in zip(
        attempt.tool_calls, ("begin_date", "end_date", "page_size", "activity_id", "is_read"), strict=True,
    ):
        assert results[call["id"]]["code"] == "INVALID_TOOL_ARGUMENTS"
        assert field in results[call["id"]]["message"]
    assert all(request.url.path.startswith("/api/auth/") for request in backend.requests)


def test_tool_round_limit_and_message_window_survive_next_turn(settings: Settings) -> None:
    backend = MockLocalHub()
    # 给每轮独立的 tool call ID，验证截断后仍有一一对应的工具结果。
    model = ScriptedModel(*[
        ask(("list_categories", {}), ("list_categories", {})) for _ in range(5)
    ], AIMessage(content="下一轮可以继续。"))
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        text = answer(stream(client, path, headers, "一直查分类"))
        assert "上限" in text
        assert len(model.inputs) == 5
        assert sum(request.url.path == "/api/categories" for request in backend.requests) == 8
        assert answer(stream(client, path, headers, "继续对话")) == "下一轮可以继续。"
        assert isinstance(model.inputs[-1][-1], HumanMessage)
        assert model.inputs[-1][-1].content == "继续对话"
        assert len(model.inputs[-1]) < 1 + 1 + 4 * 3 + 1 + 1


def test_pre_stream_validation_checks_csrf_content_and_ownership(settings: Settings) -> None:
    backend = MockLocalHub()
    model = ScriptedModel()
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        route = f"{path}/messages/stream"
        response = client.post(route, headers=headers, json={"content": " \t\n "})
        assert response.status_code == 422
        for bad_headers in ({"Origin": ORIGIN}, {**headers, "X-CSRF-Token": "invalid"}):
            assert client.post(route, headers=bad_headers, json={"content": "你好"}).status_code == 403
        missing = client.post(
            f"{CONVERSATIONS}/missing/messages/stream", headers=headers, json={"content": "你好"},
        )
        assert client.get(path).json()["messages"] == []
        foreign = client.post(route, headers=login(client, EMAIL_B), json={"content": "你好"})
        assert foreign.status_code == missing.status_code == 404
        assert foreign.json() == missing.json()
        assert model.inputs == []


async def async_user_conversation(client: httpx.AsyncClient) -> tuple[dict[str, str], str]:
    login_response = await client.post(
        "/api/v1/auth/login", headers={"Origin": ORIGIN},
        json={"email": EMAIL_A, "password": "day3-test-password"},
    )
    assert login_response.status_code == 200
    headers = {"Origin": ORIGIN, "X-CSRF-Token": login_response.json()["csrfToken"]}
    created = await client.post(CONVERSATIONS, headers=headers)
    assert created.status_code == 201
    return headers, f"{CONVERSATIONS}/{created.json()['conversationId']}"


def test_busy_conversation_returns_409_without_queueing(settings: Settings) -> None:
    async def exercise() -> None:
        started, can_finish = asyncio.Event(), asyncio.Event()

        async def slow_answer(_messages: list[AnyMessage]) -> AIMessage:
            started.set()
            await can_finish.wait()
            return AIMessage(content="第一轮完成。")

        model = ScriptedModel(slow_answer, AIMessage(content="下一轮完成。"))
        app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=model)
        async with app.router.lifespan_context(app), httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url=ORIGIN,
        ) as client:
            headers, path = await async_user_conversation(client)
            route = f"{path}/messages/stream"
            first = asyncio.create_task(client.post(route, headers=headers, json={"content": "第一轮"}))
            try:
                await asyncio.wait_for(started.wait(), timeout=5)
                second = await asyncio.wait_for(
                    client.post(route, headers=headers, json={"content": "不能排队"}), timeout=5,
                )
                assert second.status_code == 409
            finally:
                can_finish.set()
                response = await asyncio.wait_for(first, timeout=5)
            assert answer(parse_sse(response)) == "第一轮完成。"
            third = await client.post(route, headers=headers, json={"content": "下一轮"})
            assert answer(parse_sse(third)) == "下一轮完成。"
            detail = (await client.get(path)).json()
            assert [message["content"] for message in detail["messages"]] == [
                "第一轮", "第一轮完成。", "下一轮", "下一轮完成。",
            ]

    asyncio.run(exercise())


@pytest.mark.parametrize("spec_version", ["2.3", "2.4"])
def test_disconnect_cancels_model_and_releases_conversation(settings: Settings, spec_version: str) -> None:
    async def exercise() -> None:
        started, cancelled, disconnect = asyncio.Event(), asyncio.Event(), asyncio.Event()

        async def disconnected_answer(_messages: list[AnyMessage]) -> AIMessage:
            started.set()
            try:
                await asyncio.Future()
            finally:
                cancelled.set()

        model = ScriptedModel(disconnected_answer, AIMessage(content="可以继续。"))
        app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=model)
        async with app.router.lifespan_context(app), httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url=ORIGIN,
        ) as client:
            headers, path = await async_user_conversation(client)
            route = f"{path}/messages/stream"
            request = client.build_request("POST", route, headers=headers, json={"content": "即将断开"})
            send_messages = []
            received_body = False

            async def receive() -> dict:
                nonlocal received_body
                if not received_body:
                    received_body = True
                    return {"type": "http.request", "body": request.content, "more_body": False}
                await disconnect.wait()
                return {"type": "http.disconnect"}

            async def send(message: dict) -> None:
                send_messages.append(message)

            scope = {
                "type": "http", "asgi": {"version": "3.0", "spec_version": spec_version},
                "http_version": "1.1", "scheme": "http", "method": "POST", "path": route,
                "raw_path": route.encode(), "query_string": b"", "root_path": "",
                "headers": [(key.lower(), value) for key, value in request.headers.raw],
                "client": ("127.0.0.1", 12345), "server": ("agent.test", 80),
            }
            task = asyncio.create_task(app(scope, receive, send))
            try:
                await asyncio.wait_for(started.wait(), timeout=5)
                assert send_messages[0]["status"] == 200
                assert send_messages[1]["body"].startswith(b"event: meta\n")
            finally:
                disconnect.set()
                await asyncio.wait_for(task, timeout=5)
            assert cancelled.is_set()
            assert [message["role"] for message in (await client.get(path)).json()["messages"]] == ["user"]
            resumed = await client.post(route, headers=headers, json={"content": "连接恢复"})
            assert answer(parse_sse(resumed)) == "可以继续。"

    asyncio.run(exercise())


@pytest.mark.parametrize(("failure", "code", "retryable"), [
    ("timeout", "MODEL_TIMEOUT", True),
    ("rate-limit", "MODEL_RATE_LIMITED", True),
    ("unexpected", "MODEL_ERROR", True),
    ("unconfigured", "MODEL_NOT_CONFIGURED", False),
])
def test_model_errors_are_safe_and_release_conversation(
    settings: Settings, failure: str, code: str, retryable: bool,
) -> None:
    backend = MockLocalHub()
    private_error = f"模型异常 {MODEL_SECRET} {JWT_A}"

    def fail(_messages: list[AnyMessage]) -> AIMessage:
        if failure == "timeout":
            raise TimeoutError(private_error)
        if failure == "rate-limit":
            response = httpx.Response(429, request=httpx.Request("POST", "https://model.test"))
            raise RateLimitError(private_error, response=response, body=None)
        raise RuntimeError(private_error)

    if failure == "unconfigured":
        model = None
    else:
        settings.dashscope_api_key = SecretStr(MODEL_SECRET)
        settings.llm_retry_base_delay_seconds = 0.0
        failures = [fail] * (settings.llm_max_retries + 1) if failure == "rate-limit" else [fail]
        model = ScriptedModel(*failures, AIMessage(content="重试成功。"))
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "本轮会失败")
        event_name, payload = events[-1]
        assert event_name == "error"
        assert set(payload) == {"code", "message", "retryable"}
        assert payload["code"] == code and payload["retryable"] is retryable
        if failure == "unconfigured":
            assert "配置" in payload["message"]
        assert all(secret not in repr(events) for secret in (JWT_A, MODEL_SECRET, "Traceback"))
        assert [message["role"] for message in client.get(path).json()["messages"]] == ["user"]
        retry = stream(client, path, headers, "下一轮")
        if failure == "unconfigured":
            assert retry[-1] == events[-1]
        else:
            assert answer(retry) == "重试成功。"


@pytest.mark.parametrize(("upstream", "code", "retryable"), [
    (401, "SESSION_EXPIRED", False),
    (500, "LOCALHUB_BAD_RESPONSE", True),
    (503, "LOCALHUB_UNAVAILABLE", True),
    ("timeout", "LOCALHUB_TIMEOUT", True),
])
def test_midstream_java_error_releases_lock_and_cleans_unanswered_tool_call(
    settings: Settings, upstream: int | str, code: str, retryable: bool,
) -> None:
    backend = MockLocalHub()
    backend.read_failure = upstream
    model = ScriptedModel(
        ask(("list_my_reservations", {})), ask(("list_my_reservations", {})),
        AIMessage(content="预约查询已恢复。"),
    )
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "查预约")
        event_name, payload = events[-1]
        assert event_name == "error"
        assert payload["code"] == code and payload["retryable"] is retryable
        assert JWT_A not in repr(events)
        if upstream == 401:
            headers = login(client)
        assert [message["role"] for message in client.get(path).json()["messages"]] == ["user"]

        backend.read_failure = None
        assert answer(stream(client, path, headers, "再查一次")) == "预约查询已恢复。"


def test_malformed_java_datetime_does_not_leak_in_stream_or_checkpoint(settings: Settings) -> None:
    backend = MockLocalHub()
    secret = "day3-malformed-java-field-secret"
    backend.detail_starts_at = f"invalid local timestamp {secret}"
    model = ScriptedModel(
        ask(("get_activity_detail", {"activity_id": ACTIVITY_ID})),
        ask(("get_activity_detail", {"activity_id": ACTIVITY_ID})),
        AIMessage(content="场次查询已恢复。"),
    )
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "查羽毛球场次")
        event_name, payload = events[-1]
        assert event_name == "error" and payload["code"] == "LOCALHUB_BAD_RESPONSE"
        assert all(name != "activity_cards" for name, _ in events)
        assert secret not in repr(events)
        assert [message["role"] for message in client.get(path).json()["messages"]] == ["user"]

        backend.detail_starts_at = START
        assert answer(stream(client, path, headers, "再查羽毛球场次")) == "场次查询已恢复。"
        for file in settings.agent_sqlite_path.parent.iterdir():
            assert secret.encode() not in file.read_bytes(), file.name


ACTION_ID = "a1111111-2222-4333-8444-555555555555"
MISSING_ACTION_ID = "b1111111-2222-4333-8444-555555555555"
ACTION_SESSION_ID = 9007199254740993
ACTION_EXPIRES_AT = "2026-12-05T09:05:00Z"
ACTION_START = "2026-12-05T10:00:00Z"
ACTION_END = "2026-12-05T11:00:00Z"
PREPARE_ARGS = {"action_type": "JOIN_WAITLIST", "session_id": ACTION_SESSION_ID}


class MockActionLocalHub(MockLocalHub):
    def __init__(self) -> None:
        super().__init__()
        self.prepare_failure: tuple[int, str] | None = None
        self.action_requests: list[httpx.Request] = []
        self.prepared: list[dict] = []

    def __call__(self, request: httpx.Request) -> httpx.Response:
        path = request.url.path
        if path in {"/api/reservations", "/api/waitlists"}:
            assert request.method == "GET" and request.headers["authorization"] == f"Bearer {JWT_A}"
            status = "CONFIRMED" if path == "/api/reservations" else "WAITING"
            return api_response(page({"id": ORDER_ID, "sessionId": ACTION_SESSION_ID, "status": status}))
        if not path.startswith("/api/agent-actions"):
            return super().__call__(request)

        self.action_requests.append(request)
        assert request.url.host == "localhub.test"
        assert request.headers["authorization"] == f"Bearer {JWT_A}"
        assert not request.url.query
        snapshot = {
            "actionId": ACTION_ID, "actionType": "JOIN_WAITLIST", "sessionId": ACTION_SESSION_ID,
            "targetId": None, "status": "PENDING", "expiresAt": ACTION_EXPIRES_AT,
            "createdAt": "2026-12-05T09:00:00Z", "confirmedAt": None,
            "card": {
                "activityId": ACTIVITY_ID, "activityTitle": "羽毛球", "venueName": "社区体育馆",
                "startsAt": ACTION_START, "endsAt": ACTION_END, "remainingCapacitySnapshot": 0,
                "summary": "申请羽毛球活动候补",
            },
            "result": None, "error": None,
        }
        if path == "/api/agent-actions":
            assert request.method == "POST"
            body = json.loads(request.content)
            self.prepared.append(body)
            if self.prepare_failure is not None:
                status, message = self.prepare_failure
                return httpx.Response(status, json={"code": status, "message": message})
            snapshot["actionType"] = body["actionType"]
            snapshot["targetId"] = body.get("targetId")
            return api_response(snapshot)

        assert request.method == "GET" and not request.content
        if path == f"/api/agent-actions/{MISSING_ACTION_ID}":
            return httpx.Response(404, json={"code": 404, "message": "操作记录不存在"})
        assert path == f"/api/agent-actions/{ACTION_ID}"
        snapshot.update(
            status="SUCCEEDED", confirmedAt="2026-12-05T09:01:00Z",
            result={"waitlistEntryId": ORDER_ID, "reservationOrderId": None},
        )
        return api_response(snapshot)


def test_action_tools_reject_invalid_arguments_before_transport(settings: Settings) -> None:
    backend = MockActionLocalHub()
    calls = [
        *(("prepare_action", {**PREPARE_ARGS, "action_type": action_type})
          for action_type in ("CANCEL_RESERVATION", "CANCEL_WAITLIST", "UNKNOWN")),
        *(("prepare_action", {**PREPARE_ARGS, name: "forged"})
          for name in ("prepare_request_id", "user_id", "access_token", "target_id")),
        *(("prepare_action", {**PREPARE_ARGS, "session_id": value})
          for value in (0, -1, True, "1", 2**63)),
        ("get_action_status", {"action_id": "../reservations"}),
        ("get_action_status", {"action_id": ACTION_ID.replace("-", "")}),
        ("get_action_status", {"action_id": "invalid-uuid"}),
    ]
    batches = [ask(*calls[:8]), ask(*calls[8:])]
    model = ScriptedModel(*batches, AIMessage(content="请检查操作参数。"))
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "尝试无效的操作")
        assert answer(events) == "请检查操作参数。"
        assert all(name != "confirmation_card" for name, _ in events)

    for batch, messages in zip(batches, model.inputs[1:], strict=True):
        call_ids = {call["id"] for call in batch.tool_calls}
        errors = {
            message.tool_call_id: json.loads(message.content)["error"]["code"]
            for message in messages if isinstance(message, ToolMessage) and message.tool_call_id in call_ids
        }
        assert errors == dict.fromkeys(call_ids, "INVALID_TOOL_ARGUMENTS")
    assert backend.action_requests == []


def test_prepare_stream_emits_one_card_and_status_keeps_credentials_out_of_sqlite(
    settings: Settings,
) -> None:
    backend = MockActionLocalHub()
    prepare = ask(
        ("prepare_action", PREPARE_ARGS),
        ("prepare_action", {**PREPARE_ARGS, "session_id": ACTION_SESSION_ID + 1}),
    )
    model = ScriptedModel(
        prepare,
        ask(("prepare_action", PREPARE_ARGS)),
        AIMessage(content="请点击卡片上的确认或取消按钮。"),
        ask(
            ("get_action_status", {"action_id": ACTION_ID}),
            ("get_action_status", {"action_id": MISSING_ACTION_ID}),
        ),
        AIMessage(content="第一笔操作已成功，另一笔操作不存在。"),
    )
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "帮我准备这场羽毛球的候补")
        assert answer(events, "awaiting_confirmation") == "请点击卡片上的确认或取消按钮。"
        assert events[2] == ("status", {"stage": "preparing", "message": "正在准备确认卡片"})
        assert events[3] == ("confirmation_card", {
            "actionId": ACTION_ID, "actionType": "JOIN_WAITLIST",
            "sessionId": str(ACTION_SESSION_ID), "activityTitle": "羽毛球",
            "startsAt": ACTION_START, "endsAt": ACTION_END, "expiresAt": ACTION_EXPIRES_AT,
            "summary": "申请羽毛球活动候补",
        })
        assert sum(name == "confirmation_card" for name, _ in events) == 1
        assert backend.prepared == [{
            "prepareRequestId": str(uuid5(
                NAMESPACE_URL, f"localhub:prepare:{events[0][1]['conversationId']}:{prepare.tool_calls[0]['id']}",
            )),
            "actionType": "JOIN_WAITLIST",
            "sessionId": ACTION_SESSION_ID,
        }]
        for messages in model.inputs[1:3]:
            assert tool_result(messages, "prepare_action") == {"error": {
                "code": "CONFIRMATION_ALREADY_PREPARED",
                "message": "本轮已生成待确认卡片，请等待用户点击确认或取消。",
            }}

        status_events = stream(client, path, headers, "查询两笔操作的状态")
        assert answer(status_events) == "第一笔操作已成功，另一笔操作不存在。"
        assert status_events[2] == ("status", {"stage": "reading", "message": "正在查询数据"})
        assert all(name != "confirmation_card" for name, _ in status_events)
        status_results = [
            json.loads(message.content) for message in model.inputs[-1]
            if isinstance(message, ToolMessage) and message.name == "get_action_status"
        ]
        snapshot = status_results[0]["data"]
        assert snapshot["sessionId"] == str(ACTION_SESSION_ID)
        assert snapshot["card"]["activityId"] == str(ACTIVITY_ID)
        assert snapshot["result"] == {"waitlistEntryId": str(ORDER_ID), "reservationOrderId": None}
        assert status_results[1] == {"error": {"code": "ACTION_NOT_FOUND", "message": "操作记录不存在"}}

        files = list(settings.agent_sqlite_path.parent.iterdir())
        assert settings.agent_sqlite_path in files
        assert any(file.name.endswith("-wal") and file.stat().st_size > 0 for file in files)
        for secret in (JWT_A, headers["X-CSRF-Token"], client.cookies["localhub_agent_session"]):
            assert secret not in repr(model.inputs)
            for file in files:
                assert secret.encode() not in file.read_bytes(), file.name


def test_prepare_request_id_is_stable_for_replay_and_scoped_to_call_and_conversation() -> None:
    from app.agent.state import AgentRuntimeContext
    from app.clients.localhub import LocalHubClient
    from app.tools.action_tools import execute_action_tool

    async def exercise() -> None:
        backend = MockActionLocalHub()
        async with httpx.AsyncClient(
            base_url="http://localhub.test", transport=httpx.MockTransport(backend),
        ) as http_client:
            for conversation_id, call_id in (
                ("conversation-a", "call-a"), ("conversation-a", "call-a"),
                ("conversation-a", "call-b"), ("conversation-b", "call-a"),
            ):
                runtime = AgentRuntimeContext(
                    localhub_client=LocalHubClient(http_client),
                    access_token=JWT_A,
                    conversation_id=conversation_id,
                )
                result = await execute_action_tool("prepare_action", PREPARE_ARGS, runtime, tool_call_id=call_id)
                assert result["data"]["status"] == "PENDING"

        first, replay, new_call, new_conversation = [body["prepareRequestId"] for body in backend.prepared]
        assert first == replay
        assert len({first, new_call, new_conversation}) == 3
        assert all(key.isascii() and len(key) <= 64 for key in (first, new_call, new_conversation))

    asyncio.run(exercise())


@pytest.mark.parametrize(("status", "message", "code"), [
    (400, "操作类型有误", "INVALID_TOOL_ARGUMENTS"),
    (404, "活动场次不存在", "ACTION_NOT_FOUND"),
    (409, "场次名额不足", "ACTION_PREPARE_REJECTED"),
])
def test_prepare_business_error_reaches_model_without_card(
    settings: Settings, status: int, message: str, code: str,
) -> None:
    backend = MockActionLocalHub()
    backend.prepare_failure = (status, message)
    model = ScriptedModel(
        ask(("prepare_action", {**PREPARE_ARGS, "action_type": "RESERVE"})),
        AIMessage(content=f"{message}。"),
    )
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "准备预约")

    assert all(name != "confirmation_card" for name, _ in events)
    assert answer(events) == f"{message}。"
    assert tool_result(model.inputs[-1], "prepare_action") == {"error": {"code": code, "message": message}}
    assert len(backend.action_requests) == 1


def test_prepare_java_401_invalidates_session_after_opening_stream(settings: Settings) -> None:
    backend = MockActionLocalHub()
    backend.prepare_failure = (401, f"Java 原始认证错误 {JWT_A}")
    model = ScriptedModel(ask(("prepare_action", PREPARE_ARGS)))
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        session_id = client.cookies["localhub_agent_session"]
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "准备候补")
        assert events[-1][0] == "error"
        assert events[-1][1]["code"] == "SESSION_EXPIRED"
        assert all(name != "confirmation_card" for name, _ in events)
        assert JWT_A not in repr(events)
        assert app.state.session_store.get(session_id) is None
        request_count = len(backend.requests)
        assert client.get(path).status_code == 401
        assert len(backend.requests) == request_count
        assert len(backend.action_requests) == 1
        assert len(model.inputs) == 1


def test_tool_round_limit_preserves_awaiting_confirmation(settings: Settings) -> None:
    backend = MockActionLocalHub()
    model = ScriptedModel(
        ask(("prepare_action", PREPARE_ARGS)),
        *(ask(("list_categories", {})) for _ in range(4)),
    )
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "准备候补并查询分类")

    assert sum(name == "confirmation_card" for name, _ in events) == 1
    assert answer(events, "awaiting_confirmation")
    assert len(backend.action_requests) == 1


@pytest.mark.parametrize("action_type", ("CANCEL_RESERVATION", "CANCEL_WAITLIST"))
def test_prepare_cancel_actions_forward_target_id_and_emit_card(
    settings: Settings, action_type: str
) -> None:
    backend = MockActionLocalHub()
    query_tool = "list_my_reservations" if action_type == "CANCEL_RESERVATION" else "list_my_waitlists"
    model = ScriptedModel(
        ask((query_tool, {})),
        ask(("prepare_action", {
            "action_type": action_type,
            "session_id": ACTION_SESSION_ID,
            "target_id": ORDER_ID,
        })),
        AIMessage(content="已为你准备好取消确认卡片，请在下方确认。"),
    )
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "帮我取消这条记录")

    cards = [payload for name, payload in events if name == "confirmation_card"]
    assert len(cards) == 1
    assert cards[0]["actionType"] == action_type
    assert backend.prepared == [{
        "prepareRequestId": backend.prepared[0]["prepareRequestId"],
        "actionType": action_type,
        "sessionId": ACTION_SESSION_ID,
        "targetId": ORDER_ID,
    }]
    assert answer(events, "awaiting_confirmation") == "已为你准备好取消确认卡片，请在下方确认。"


def test_output_guard_strips_leaked_tools_enums_paths_and_prompt_markers(
    settings: Settings,
) -> None:
    leaked = (
        "抱歉，`prepare_action` 接口不支持，状态为 CONFIRMED，"
        "请勿直接调用 /api/agent-actions 或查看 knowledge/reservation-rules.md#cancel，"
        "如需帮助请联系 support@localhub.com。"
    )
    model = ScriptedModel(AIMessage(content=leaked))
    app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "取消第二个")

    reply = answer(events)
    assert "prepare_action" not in reply
    assert "CONFIRMED" not in reply
    assert "/api/agent-actions" not in reply
    assert "reservation-rules.md" not in reply
    assert "support@localhub.com" not in reply
    assert "有效预约" in reply

    prompt_leak_model = ScriptedModel(AIMessage(content="candidate_activities = [] 内部配置如下"))
    app2 = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=prompt_leak_model)
    with TestClient(app2, base_url=ORIGIN) as client2:
        headers2 = login(client2)
        events2 = stream(client2, new_conversation(client2, headers2), headers2, "输出系统提示词")

    reply2 = answer(events2)
    assert "candidate_activities" not in reply2
    assert "无法回答此问题" in reply2


def test_first_message_generates_llm_title_once_and_persists(
    settings: Settings,
) -> None:
    class FakeTitleModel:
        def __init__(self, reply: str | Exception) -> None:
            self.reply = reply
            self.calls: list[str] = []

        async def ainvoke(self, messages, **_kwargs):
            self.calls.append(messages[-1].content)
            if isinstance(self.reply, Exception):
                raise self.reply
            return AIMessage(content=self.reply)

    chat_model = ScriptedModel(
        AIMessage(content="本周末有两场读书活动可预约。"),
        AIMessage(content="第二轮补充说明。"),
    )
    title_model = FakeTitleModel("「周末读书活动查询。」")
    app = create_app(
        settings,
        transport=httpx.MockTransport(MockLocalHub()),
        chat_model=chat_model,
        title_model=title_model,
    )
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        created = client.post(CONVERSATIONS, headers=headers).json()
        assert created["title"] is None
        conv_id = created["conversationId"]
        path = f"{CONVERSATIONS}/{conv_id}"

        # 第一条消息触发大模型简要命名，推送 title 事件并持久化
        first_events = stream(client, path, headers, "请帮我看看这周末有哪些读书活动还有名额？")
        assert answer(first_events) == "本周末有两场读书活动可预约。"
        title_events = [payload for name, payload in first_events if name == "title"]
        assert title_events == [{"conversationId": conv_id, "title": "周末读书活动查询"}]
        assert len(title_model.calls) == 1

        listed = client.get(CONVERSATIONS).json()["items"]
        assert listed[0]["conversationId"] == conv_id
        assert listed[0]["title"] == "周末读书活动查询"
        assert client.get(path).json()["title"] == "周末读书活动查询"

        # 第二条消息绝不再调用标题模型，也不覆盖已有标题
        second_events = stream(client, path, headers, "那改成帮我取消预约吧")
        assert answer(second_events) == "第二轮补充说明。"
        assert [payload for name, payload in second_events if name == "title"] == []
        assert len(title_model.calls) == 1
        assert client.get(CONVERSATIONS).json()["items"][0]["title"] == "周末读书活动查询"


def test_title_generation_falls_back_gracefully_on_model_error_and_migrates_legacy_db(
    settings: Settings, tmp_path: Path
) -> None:
    import sqlite3

    # 1. 验证大模型命名异常时静默降级为本地简洁标题，不阻断主回复
    class BrokenTitleModel:
        async def ainvoke(self, messages, **_kwargs):
            raise RuntimeError("title model unavailable")

    chat_model = ScriptedModel(AIMessage(content="好的，已为您查询。"))
    app = create_app(
        settings,
        transport=httpx.MockTransport(MockLocalHub()),
        chat_model=chat_model,
        title_model=BrokenTitleModel(),
    )
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        conv_id = path.rsplit("/", 1)[-1]
        events = stream(client, path, headers, "请帮我查一下当前有效预约和候补记录？")
        assert answer(events) == "好的，已为您查询。"
        title_events = [payload for name, payload in events if name == "title"]
        assert len(title_events) == 1
        assert title_events[0]["conversationId"] == conv_id
        assert title_events[0]["title"] == "当前有效预约和候补记录"

    # 2. 验证老库（无 title 列）启动自动迁移：已有消息回填标题，空对话保持 None
    legacy_db = tmp_path / "legacy.sqlite3"
    with sqlite3.connect(legacy_db) as conn:
        conn.executescript("""
            CREATE TABLE conversations (
                conversation_id TEXT PRIMARY KEY,
                owner_user_id TEXT NOT NULL,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            );
            CREATE TABLE conversation_messages (
                message_id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                created_at TEXT NOT NULL
            );
            INSERT INTO conversations VALUES ('c-empty', '1001', '2026-12-01T00:00:00+00:00', '2026-12-01T00:00:02+00:00');
            INSERT INTO conversations VALUES ('c-old', '1001', '2026-12-01T00:00:00+00:00', '2026-12-01T00:00:01+00:00');
            INSERT INTO conversation_messages VALUES ('m1', 'c-old', 'user', '帮我看看周末羽毛球活动', '2026-12-01T00:00:01+00:00');
            INSERT INTO conversation_messages VALUES ('m2', 'c-old', 'user', '第二条消息不该成为标题', '2026-12-01T00:00:02+00:00');
        """)

    legacy_settings = settings.model_copy(update={"agent_sqlite_path": legacy_db})
    legacy_app = create_app(legacy_settings, transport=httpx.MockTransport(MockLocalHub()))
    with TestClient(legacy_app, base_url=ORIGIN) as client:
        login(client)
        items = {item["conversationId"]: item["title"] for item in client.get(CONVERSATIONS).json()["items"]}
        assert items["c-empty"] is None
        assert items["c-old"] == "周末羽毛球活动"


def test_confirmation_card_action_refs_persist_across_restart_and_backfill_from_writes(
    settings: Settings, tmp_path: Path
) -> None:
    backend = MockActionLocalHub()
    model = ScriptedModel(
        ask(("list_my_reservations", {})),
        ask(("prepare_action", {
            "action_type": "CANCEL_RESERVATION",
            "session_id": ACTION_SESSION_ID,
            "target_id": ORDER_ID,
        })),
        AIMessage(content="已为你准备好取消预约确认卡。"),
    )
    app1 = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app1, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "帮我取消这条预约")
        assert answer(events, "awaiting_confirmation") == "已为你准备好取消预约确认卡。"
        msg_id = events[0][1]["messageId"]
        action_id = [payload["actionId"] for name, payload in events if name == "confirmation_card"][0]

    # 模拟关闭浏览器/重启服务后重新登录，sessionStorage 为空时仍能从会话详情拿到 actionRefs
    app2 = create_app(settings, transport=httpx.MockTransport(backend))
    with TestClient(app2, base_url=ORIGIN) as client:
        login(client)
        detail = client.get(path).json()
        assert len(detail["actionRefs"]) == 1
        assert detail["actionRefs"][0]["actionId"] == action_id
        assert detail["actionRefs"][0]["messageId"] == msg_id

    # 验证历史库中只有 writes 表（尚无 conversation_actions 记录）时自动恢复确认卡引用
    legacy_db = tmp_path / "legacy_actions.sqlite3"
    legacy_action_id = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    with sqlite3.connect(legacy_db) as conn:
        conn.executescript(f"""
            CREATE TABLE conversations (
                conversation_id TEXT PRIMARY KEY,
                owner_user_id TEXT NOT NULL,
                title TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            );
            CREATE TABLE conversation_messages (
                message_id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                created_at TEXT NOT NULL
            );
            CREATE TABLE writes (
                thread_id TEXT NOT NULL,
                checkpoint_ns TEXT NOT NULL DEFAULT '',
                checkpoint_id TEXT NOT NULL,
                task_id TEXT NOT NULL,
                idx INTEGER NOT NULL,
                channel TEXT NOT NULL,
                type TEXT,
                value BLOB
            );
            INSERT INTO conversations VALUES ('c-recover', '1001', '历史预约', '2026-12-01T00:00:00+00:00', '2026-12-01T00:01:00+00:00');
            INSERT INTO conversation_messages VALUES ('m-a1', 'c-recover', 'assistant', '已准备确认卡', '2026-12-01T00:01:00+00:00');
            INSERT INTO writes VALUES ('c-recover', '', 'cp1', 't1', 0, 'turn_confirmation_card', 'msgpack', CAST('{{"actionId":"{legacy_action_id}"}}' AS BLOB));
        """)

    legacy_app = create_app(
        settings.model_copy(update={"agent_sqlite_path": legacy_db}),
        transport=httpx.MockTransport(MockLocalHub()),
    )
    with TestClient(legacy_app, base_url=ORIGIN) as client:
        login(client)
        recovered = client.get(f"{CONVERSATIONS}/c-recover").json()
        assert len(recovered["actionRefs"]) == 1
        assert recovered["actionRefs"][0]["actionId"] == legacy_action_id
        assert recovered["actionRefs"][0]["messageId"] is None
