from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Literal

import httpx
import pytest
from fastapi.testclient import TestClient

from app.auth.session_store import SESSION_COOKIE_NAME, SessionStore
from app.clients.localhub import UPSTREAM_ERRORS
from app.config import Settings
from app.main import create_app


ORIGIN = "http://agent.test"
TOKEN = "unit-test.jwt.actions"
ACTION_ID = "c0000000-0000-4000-8000-000000000001"
LARGE_ID = 9007199254740993
TIMESTAMP = "2026-12-02T02:05:00.123Z"
type Operation = Literal["get", "confirm", "reject"]


def action_snapshot(status: str, action_type: str) -> dict:
    target_id = LARGE_ID + 1 if action_type.startswith("CANCEL_") else None
    result = None
    if status == "SUCCEEDED":
        is_waitlist = action_type in {"JOIN_WAITLIST", "CANCEL_WAITLIST"}
        business_id = target_id if target_id is not None else LARGE_ID + 3
        result = {
            "reservationOrderId": None if is_waitlist else business_id,
            "waitlistEntryId": business_id if is_waitlist else None,
        }
    return {
        "actionId": ACTION_ID,
        "actionType": action_type,
        "sessionId": LARGE_ID,
        "targetId": target_id,
        "status": status,
        "expiresAt": TIMESTAMP,
        "confirmedAt": TIMESTAMP if status in {"SUCCEEDED", "FAILED", "EXECUTING", "UNKNOWN"} else None,
        "createdAt": TIMESTAMP,
        "card": {
            "activityId": LARGE_ID + 2,
            "activityTitle": "羽毛球活动",
            "venueName": "运动中心",
            "startsAt": "2026-12-03T02:00:00Z",
            "endsAt": "2026-12-03T03:00:00Z",
            "remainingCapacitySnapshot": 0,
            "summary": "确认申请羽毛球活动候补",
        },
        "result": result,
        "error": {"code": "CONFLICT", "message": "场次仍有名额，请直接预约"} if status == "FAILED" else None,
    }


def method(operation: Operation) -> str:
    return "GET" if operation == "get" else "POST"


def suffix(operation: Operation) -> str:
    return "" if operation == "get" else f"/{operation}"


def url(operation: Operation, action_id: str = ACTION_ID) -> str:
    return f"/api/v1/actions/{action_id}{suffix(operation)}"


class Backend:
    def __init__(self) -> None:
        self.calls: list[httpx.Request] = []
        self.reply = httpx.Response(200, json={"data": action_snapshot("PENDING", "JOIN_WAITLIST")})
        self.network_error: type[httpx.RequestError] | None = None

    def __call__(self, request: httpx.Request) -> httpx.Response:
        self.calls.append(request)
        assert request.url.path.startswith("/api/agent-actions/")
        assert request.headers["Authorization"] == f"Bearer {TOKEN}"
        assert not request.url.query and not request.content
        if self.network_error:
            raise self.network_error(TOKEN, request=request)
        return self.reply


@pytest.fixture
def api(tmp_path: Path):
    backend = Backend()
    app = create_app(
        Settings(
            _env_file=None,
            localhub_base_url="http://localhub.test",
            agent_sqlite_path=tmp_path / "actions.sqlite3",
            allowed_origins=[f"{ORIGIN}/"],
        ),
        transport=httpx.MockTransport(backend),
    )
    with TestClient(app, base_url=ORIGIN) as client:
        yield client, app.state.session_store, backend


def sign_in(client: TestClient, store: SessionStore) -> tuple[str, dict[str, str]]:
    session_id, session = store.create(TOKEN, datetime.now(UTC) + timedelta(hours=1))
    client.cookies.set(SESSION_COOKIE_NAME, session_id)
    return session_id, {"Origin": ORIGIN, "X-CSRF-Token": session.csrf_token}


@pytest.mark.parametrize("operation,http_status,status,action_type", [
    ("get", 200, "PENDING", "CANCEL_WAITLIST"),
    ("get", 200, "EXECUTING", "RESERVE"),
    ("get", 200, "UNKNOWN", "RESERVE"),
    ("get", 200, "SUCCEEDED", "CANCEL_WAITLIST"),
    ("get", 200, "FAILED", "JOIN_WAITLIST"),
    ("confirm", 202, "EXECUTING", "RESERVE"),
    ("confirm", 202, "UNKNOWN", "CANCEL_WAITLIST"),
    ("confirm", 200, "SUCCEEDED", "RESERVE"),
    ("confirm", 200, "SUCCEEDED", "JOIN_WAITLIST"),
    ("confirm", 200, "SUCCEEDED", "CANCEL_WAITLIST"),
    ("confirm", 200, "FAILED", "JOIN_WAITLIST"),
    ("reject", 200, "REJECTED", "JOIN_WAITLIST"),
])
def test_proxy_preserves_snapshot_and_long_ids(api, operation, http_status, status, action_type) -> None:
    client, store, backend = api
    _, headers = sign_in(client, store)
    expected = action_snapshot(status, action_type)
    backend.reply = httpx.Response(http_status, json={"code": 200, "data": expected})

    response = client.request(
        method(operation), url(operation, ACTION_ID.upper()),
        headers={} if operation == "get" else headers,
    )

    assert response.status_code == http_status
    assert response.headers["cache-control"] == "no-store"
    expected["sessionId"] = str(LARGE_ID)
    if expected["targetId"] is not None:
        expected["targetId"] = str(LARGE_ID + 1)
    expected["card"]["activityId"] = str(LARGE_ID + 2)
    if expected["result"] is not None:
        expected["result"] = {
            key: None if value is None else str(value) for key, value in expected["result"].items()
        }
    assert response.json() == expected
    assert [(req.method, req.url.path) for req in backend.calls] == [
        (method(operation), f"/api/agent-actions/{ACTION_ID}{suffix(operation)}")
    ]


@pytest.mark.parametrize("operation,http_status,status", [
    ("confirm", 202, "PENDING"),
    ("confirm", 202, "SUCCEEDED"),
    ("confirm", 202, "FAILED"),
    ("confirm", 202, None),
    ("confirm", 200, "EXECUTING"),
    ("confirm", 200, "UNKNOWN"),
    ("get", 202, "EXECUTING"),
    ("reject", 202, "UNKNOWN"),
])
def test_proxy_rejects_invalid_action_http_status(api, operation, http_status, status) -> None:
    client, store, backend = api
    _, headers = sign_in(client, store)
    backend.reply = httpx.Response(
        http_status, json={"code": 200, "data": action_snapshot(status, "RESERVE") if status else {}}
    )

    response = client.request(method(operation), url(operation), headers=headers)

    assert response.status_code == 502
    assert response.json() == {"detail": UPSTREAM_ERRORS[502]}
    assert response.headers["cache-control"] == "no-store"


@pytest.mark.parametrize("operation", ["get", "confirm", "reject"])
def test_proxy_requires_cookie(api, operation) -> None:
    client, _, backend = api
    response = client.request(method(operation), url(operation))
    assert response.status_code == 401
    assert response.headers["cache-control"] == "no-store"
    assert backend.calls == []


@pytest.mark.parametrize("operation", ["confirm", "reject"])
def test_write_requires_exact_origin_and_csrf(api, operation) -> None:
    client, store, backend = api
    _, headers = sign_in(client, store)
    for rejected_headers in (
        {"X-CSRF-Token": headers["X-CSRF-Token"]},
        {**headers, "Origin": "null"},
        {**headers, "Origin": f"{ORIGIN}/"},
        {**headers, "Origin": f"{ORIGIN}:81"},
        {"Origin": ORIGIN},
        {**headers, "X-CSRF-Token": "wrong"},
    ):
        response = client.post(url(operation), headers=rejected_headers)
        assert response.status_code == 403
        assert response.headers["cache-control"] == "no-store"
    assert backend.calls == []


@pytest.mark.parametrize("operation", ["get", "confirm", "reject"])
def test_proxy_rejects_query_body_and_noncanonical_ids(api, operation) -> None:
    client, store, backend = api
    _, headers = sign_in(client, store)
    for path, content in (
        (f"{url(operation)}?sessionId=1", b""),
        (url(operation), b"{}"),
        (url(operation), b" "),
        (url(operation, "not-a-uuid"), b""),
        (url(operation, ACTION_ID.replace("-", "")), b""),
        (url(operation, "%2e%2e%2freservations"), b""),
    ):
        response = client.request(method(operation), path, headers=headers, content=content)
        assert response.status_code == 400
        assert response.headers["cache-control"] == "no-store"
        if path != url(operation) and "?" not in path:
            assert response.json() == {"detail": "操作ID格式不正确"}
    assert backend.calls == []


@pytest.mark.parametrize("operation,status,payload,detail", [
    ("confirm", 409, {"code": 409, "message": " \r操作已过期\n", "data": None}, "操作已过期"),
    ("get", 404, {"code": 404, "message": "操作记录不存在"}, "操作记录不存在"),
    ("reject", 400, {"code": 400, "message": "当前状态不支持拒绝"}, "当前状态不支持拒绝"),
    ("reject", 400, {"code": 409, "message": "错误状态码"}, "操作请求参数不合法"),
    ("get", 404, {"code": "404", "message": "错误状态码类型"}, "操作记录不存在"),
    ("confirm", 409, {"code": 409, "message": " \u0000\t\u202e"}, "当前操作状态不允许此操作"),
    ("confirm", 409, {"code": 409, "message": 1}, "当前操作状态不允许此操作"),
    ("confirm", 409, {"code": 409, "message": f"操作未完成{'甲' * 200}{TOKEN}"}, "当前操作状态不允许此操作"),
    ("confirm", 409, {"code": 409, "message": f" {'甲' * 210} "}, "甲" * 200),
])
def test_proxy_validates_and_sanitizes_business_errors(api, operation, status, payload, detail) -> None:
    client, store, backend = api
    session_id, headers = sign_in(client, store)
    backend.reply = httpx.Response(status, json=payload)
    response = client.request(method(operation), url(operation), headers=headers)
    assert response.status_code == status
    assert response.json() == {"detail": detail}
    assert response.headers["cache-control"] == "no-store"
    assert store.get(session_id) is not None


@pytest.mark.parametrize("operation", ["get", "confirm", "reject"])
def test_java_401_invalidates_session_and_deletes_cookie(api, operation) -> None:
    client, store, backend = api
    session_id, headers = sign_in(client, store)
    backend.reply = httpx.Response(401, json={"code": 401, "message": TOKEN})
    response = client.request(method(operation), url(operation), headers=headers)
    assert response.status_code == 401
    assert response.json() == {"detail": "登录已失效，请重新登录"}
    assert response.headers["cache-control"] == "no-store"
    assert response.headers["set-cookie"].startswith(f'{SESSION_COOKIE_NAME}=""')
    assert "Max-Age=0" in response.headers["set-cookie"]
    assert store.get(session_id) is None
    response = client.request(method(operation), url(operation), headers={
        **headers, "Cookie": f"{SESSION_COOKIE_NAME}={session_id}",
    })
    assert response.status_code == 401
    assert len(backend.calls) == 1


@pytest.mark.parametrize("upstream_status,network_error,status", [
    (503, None, 503),
    (504, None, 504),
    (500, None, 502),
    (200, None, 502),
    (200, httpx.ReadTimeout, 504),
    (200, httpx.ConnectError, 502),
])
def test_upstream_failure_leaves_session_usable(api, upstream_status, network_error, status) -> None:
    client, store, backend = api
    session_id, headers = sign_in(client, store)
    backend.reply = httpx.Response(upstream_status, content=TOKEN)
    backend.network_error = network_error

    response = client.post(url("confirm"), headers=headers)
    assert response.status_code == status
    assert response.json() == {"detail": UPSTREAM_ERRORS[status]}
    assert response.headers["cache-control"] == "no-store"
    assert "set-cookie" not in response.headers
    assert store.get(session_id) is not None
    backend.reply = httpx.Response(200, json={"data": action_snapshot("SUCCEEDED", "JOIN_WAITLIST")})
    backend.network_error = None
    assert client.get(url("get")).status_code == 200


@pytest.mark.parametrize("field,value", [
    ("sessionId", str(LARGE_ID)),
    ("targetId", True),
    ("expiresAt", "2026-12-02T02:05:00"),
    ("confirmedAt", "2026-12-02T02:05:00+08:00"),
    ("createdAt", "2026-02-30T02:05:00Z"),
    ("status", "ANY_OTHER_STATUS"),
    ("result", {"reservationOrderId": None, "waitlistEntryId": str(LARGE_ID)}),
])
def test_invalid_action_snapshot_is_a_safe_502(api, field, value) -> None:
    client, store, backend = api
    sign_in(client, store)
    data = action_snapshot("PENDING", "JOIN_WAITLIST")
    data[field] = value
    backend.reply = httpx.Response(200, json={"data": data})
    response = client.get(url("get"))
    assert response.status_code == 502
    assert response.json() == {"detail": UPSTREAM_ERRORS[502]}
    assert response.headers["cache-control"] == "no-store"
