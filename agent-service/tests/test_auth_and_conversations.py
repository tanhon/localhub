import asyncio
import json
from datetime import UTC, datetime, timedelta
from email.utils import format_datetime
from pathlib import Path
from typing import Literal, cast

import aiosqlite
import httpx
import pytest
from fastapi.testclient import TestClient
from httpx2 import Response as ClientResponse

from app.auth.session_store import SESSION_COOKIE_NAME, SessionStore
from app.config import Settings
from app.main import create_app
from app.storage import conversations
from app.storage.conversations import ConversationNotFoundError, ConversationStore, MessageRole


ORIGIN = "http://agent.test"
PASSWORD = "unit-test-password"
EMAIL_A = "a@example.test"
EMAIL_B = "b@example.test"
USER_A = 9007199254740993
USER_B = 1002
TOKEN_A = "unit-test.jwt.account-a"
TOKEN_B = "unit-test.jwt.account-b"
CONVERSATIONS = "/api/v1/conversations"
Outcome = int | Literal["timeout", "network-error", "malformed-json", "malformed-data"]


class MockLocalHub:
    def __init__(self) -> None:
        self.calls: list[tuple[str, str]] = []
        self.outcomes: dict[str, Outcome] = {}
        self.revoked: set[str] = set()
        self.expires_at = (datetime.now(UTC) + timedelta(hours=1)).replace(microsecond=0)

    def __call__(self, request: httpx.Request) -> httpx.Response:
        assert request.url.host == "localhub.test"
        operation = request.url.path.rsplit("/", 1)[-1]
        assert request.url.path == f"/api/auth/{operation}"
        self.calls.append((request.method, request.url.path))
        outcome = self.outcomes.get(operation, 200)
        if outcome == "timeout":
            raise httpx.ReadTimeout(f"timeout: {TOKEN_A} {PASSWORD}", request=request)
        if outcome == "network-error":
            raise httpx.ConnectError(f"connection failed: {TOKEN_A} {PASSWORD}", request=request)
        if outcome == "malformed-json":
            return httpx.Response(200, content=f"invalid JSON: {TOKEN_A} {PASSWORD}")
        if outcome == "malformed-data":
            return httpx.Response(200, json={"data": {"accessToken": TOKEN_A, "password": PASSWORD}})
        if outcome != 200:
            assert isinstance(outcome, int)
            return httpx.Response(outcome, json={"detail": f"{TOKEN_A} {PASSWORD}"})

        if operation == "login":
            assert request.method == "POST"
            assert "authorization" not in request.headers
            payload = json.loads(request.content)
            assert payload["password"] == PASSWORD
            assert set(payload) == {"email", "password"}
            email = payload["email"]
            assert email in {EMAIL_A, EMAIL_B}
            account_a = email == EMAIL_A
            token = TOKEN_A if account_a else TOKEN_B
            self.revoked.discard(token)
            return httpx.Response(200, json={"data": {
                "accessToken": token,
                "tokenType": "Bearer",
                "expiresAt": self.expires_at.isoformat().replace("+00:00", "Z"),
                "userId": USER_A if account_a else USER_B,
                "displayName": "张三" if account_a else "李四",
            }})

        authorization = request.headers["authorization"]
        assert authorization in {f"Bearer {TOKEN_A}", f"Bearer {TOKEN_B}"}
        token = authorization.removeprefix("Bearer ")
        if token in self.revoked:
            return httpx.Response(401)
        if operation == "logout":
            assert request.method == "POST"
            self.revoked.add(token)
            return httpx.Response(200)

        assert operation == "me" and request.method == "GET"
        account_a = token == TOKEN_A
        return httpx.Response(200, json={"data": {
            "id": USER_A if account_a else USER_B,
            "email": EMAIL_A if account_a else EMAIL_B,
            "displayName": "张三" if account_a else "李四",
            "avatarUrl": None,
            "systemRole": "USER",
        }})


@pytest.fixture
def settings(tmp_path: Path) -> Settings:
    return Settings(
        _env_file=None,
        localhub_base_url="http://localhub.test",
        agent_sqlite_path=tmp_path / "nested" / "test.sqlite3",
        allowed_origins=[f"{ORIGIN}/"],
    )


def login(client: TestClient, email: str = EMAIL_A, origin: str = ORIGIN) -> ClientResponse:
    return client.post(
        "/api/v1/auth/login", headers={"Origin": origin}, json={"email": email, "password": PASSWORD}
    )


def write_headers(csrf_token: str) -> dict[str, str]:
    return {"Origin": ORIGIN, "X-CSRF-Token": csrf_token}


def old_cookie(session_id: str) -> dict[str, str]:
    return {"Cookie": f"{SESSION_COOKIE_NAME}={session_id}"}


def assert_no_credentials(response: ClientResponse) -> None:
    for secret in (TOKEN_A, TOKEN_B, PASSWORD):
        assert secret not in response.text
        assert secret not in str(response.headers)


def assert_cookie_cleared(response: ClientResponse) -> None:
    assert response.headers["set-cookie"].startswith(f'{SESSION_COOKIE_NAME}=""')
    assert "Max-Age=0" in response.headers["set-cookie"]
    assert response.headers["cache-control"] == "no-store"


def test_login_sets_cookie_and_rotates_session(settings: Settings) -> None:
    backend = MockLocalHub()
    app = create_app(settings, transport=httpx.MockTransport(backend))
    with TestClient(app, base_url=ORIGIN) as client:
        first = login(client)
        assert first.status_code == 200
        cookie = first.headers["set-cookie"]
        assert "HttpOnly" in cookie
        assert "samesite=strict" in cookie.lower()
        assert "Path=/" in cookie
        assert "Domain=" not in cookie and "Secure" not in cookie
        assert f"expires={format_datetime(backend.expires_at, usegmt=True)}" in cookie
        assert first.headers["cache-control"] == "no-store"
        first_csrf = first.json()["csrfToken"]
        assert first_csrf
        assert first.json() == {
            "userId": str(USER_A),
            "displayName": "张三",
            "expiresAt": backend.expires_at.isoformat(),
            "csrfToken": first_csrf,
        }
        assert_no_credentials(first)
        first_id = client.cookies[SESSION_COOKIE_NAME]
        store: SessionStore = app.state.session_store
        session = store.get(first_id)
        assert session is not None
        assert TOKEN_A not in repr(session) and first_csrf not in repr(session)

        second = login(client)
        assert second.status_code == 200
        assert second.json()["csrfToken"] != first_csrf
        assert client.cookies[SESSION_COOKIE_NAME] != first_id
        assert store.get(first_id) is None
        assert client.get("/api/v1/auth/me").status_code == 200
        assert client.get("/api/v1/auth/me", headers=old_cookie(first_id)).status_code == 401
        assert backend.calls.count(("GET", "/api/auth/me")) == 1
        assert_no_credentials(second)


def test_https_cookie_is_secure(settings: Settings) -> None:
    origin = "https://agent.test"
    settings.allowed_origins = [origin]
    app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()))
    with TestClient(app, base_url=origin) as client:
        response = login(client, origin=origin)
        assert response.status_code == 200
        assert "Secure" in response.headers["set-cookie"]
        response = client.post("/api/v1/auth/logout", headers={
            "Origin": origin, "X-CSRF-Token": response.json()["csrfToken"],
        })
        assert response.status_code == 204
        assert_cookie_cleared(response)
        assert "Secure" in response.headers["set-cookie"]


@pytest.mark.parametrize("origin", [
    None, "", "null", "https://agent.test", "http://agent.test:81",
    "http://agent.test.evil.test", "http://agent.test/path",
])
def test_login_requires_exact_origin(settings: Settings, origin: str | None) -> None:
    backend = MockLocalHub()
    app = create_app(settings, transport=httpx.MockTransport(backend))
    with TestClient(app, base_url=ORIGIN) as client:
        response = client.post(
            "/api/v1/auth/login",
            headers={} if origin is None else {"Origin": origin},
            json={"email": EMAIL_A, "password": PASSWORD},
        )
        assert response.status_code == 403
        assert backend.calls == []


@pytest.mark.parametrize(
    ("content_type", "content", "status"),
    [
        ("application/json", f'{{"password":"{PASSWORD}"', 422),
        ("application/json", json.dumps({"email": "", "password": PASSWORD}), 422),
        ("application/json", json.dumps({"email": EMAIL_A, "password": ""}), 422),
        ("application/json", json.dumps({"email": EMAIL_A, "password": [PASSWORD]}), 422),
        ("application/json", json.dumps({"email": EMAIL_A, "password": PASSWORD, "userId": 42}), 422),
        ("text/plain", json.dumps({"email": EMAIL_A, "password": PASSWORD}), 400),
    ],
    ids=["invalid-json", "empty-email", "empty-password", "wrong-type", "extra-field", "not-json"],
)
def test_invalid_login_body_does_not_leak(
    settings: Settings, content_type: str, content: str, status: int
) -> None:
    backend = MockLocalHub()
    app = create_app(settings, transport=httpx.MockTransport(backend))
    with TestClient(app, base_url=ORIGIN) as client:
        response = client.post(
            "/api/v1/auth/login",
            headers={"Origin": ORIGIN, "Content-Type": content_type},
            content=content,
        )
        assert response.status_code == status
        assert_no_credentials(response)
        assert backend.calls == []


@pytest.mark.parametrize(("outcome", "status"), [
    (400, 400), (401, 401), (503, 503), (500, 502),
    ("timeout", 504), ("network-error", 502), ("malformed-json", 502), ("malformed-data", 502),
])
def test_login_maps_java_errors(
    settings: Settings, outcome: Outcome, status: int, caplog: pytest.LogCaptureFixture
) -> None:
    caplog.set_level("DEBUG", logger="httpx")
    backend = MockLocalHub()
    backend.outcomes["login"] = outcome
    app = create_app(settings, transport=httpx.MockTransport(backend))
    with TestClient(app, base_url=ORIGIN) as client:
        response = login(client)
        assert response.status_code == status
        assert "set-cookie" not in response.headers
        assert_no_credentials(response)
        assert TOKEN_A not in caplog.text and PASSWORD not in caplog.text


def test_me_revalidates_java_and_clears_revoked_session(settings: Settings) -> None:
    backend = MockLocalHub()
    app = create_app(settings, transport=httpx.MockTransport(backend))
    with TestClient(app, base_url=ORIGIN) as client:
        assert client.get("/api/v1/auth/me").status_code == 401
        assert backend.calls == []
        csrf = login(client).json()["csrfToken"]
        session_id = client.cookies[SESSION_COOKIE_NAME]
        response = client.get("/api/v1/auth/me")
        assert response.status_code == 200
        assert response.headers["cache-control"] == "no-store"
        assert response.json() == {
            "id": str(USER_A), "email": EMAIL_A, "displayName": "张三",
            "avatarUrl": None, "systemRole": "USER", "csrfToken": csrf,
        }
        assert_no_credentials(response)

        backend.revoked.add(TOKEN_A)
        revoked = client.get("/api/v1/auth/me")
        assert revoked.status_code == 401
        assert_cookie_cleared(revoked)
        assert app.state.session_store.get(session_id) is None
        backend.revoked.clear()
        assert client.get("/api/v1/auth/me", headers=old_cookie(session_id)).status_code == 401
        assert backend.calls.count(("GET", "/api/auth/me")) == 2


def test_expired_session_is_removed_without_calling_java(settings: Settings) -> None:
    backend = MockLocalHub()
    app = create_app(settings, transport=httpx.MockTransport(backend))
    with TestClient(app, base_url=ORIGIN) as client:
        store: SessionStore = app.state.session_store
        session_id, _ = store.create(TOKEN_A, datetime.now(UTC) - timedelta(seconds=1))
        response = client.get("/api/v1/auth/me", headers=old_cookie(session_id))
        assert response.status_code == 401
        assert_cookie_cleared(response)
        assert store.get(session_id) is None
        assert backend.calls == []


@pytest.mark.parametrize(("operation", "outcome", "status"), [
    ("me", 503, 503), ("me", "timeout", 504), ("me", "malformed-data", 502),
    ("logout", 503, 503), ("logout", "timeout", 504), ("logout", "network-error", 502),
])
def test_java_failure_preserves_cookie_for_retry(
    settings: Settings, operation: str, outcome: Outcome, status: int
) -> None:
    backend = MockLocalHub()
    app = create_app(settings, transport=httpx.MockTransport(backend))
    with TestClient(app, base_url=ORIGIN) as client:
        headers = write_headers(login(client).json()["csrfToken"])
        session_id = client.cookies[SESSION_COOKIE_NAME]
        method = "GET" if operation == "me" else "POST"
        path = f"/api/v1/auth/{operation}"
        backend.outcomes[operation] = outcome

        response = client.request(method, path, headers=headers)
        assert response.status_code == status
        assert "set-cookie" not in response.headers
        assert client.cookies[SESSION_COOKIE_NAME] == session_id
        assert app.state.session_store.get(session_id) is not None
        assert_no_credentials(response)

        del backend.outcomes[operation]
        retried = client.request(method, path, headers=headers)
        assert retried.status_code == (200 if operation == "me" else 204)
        if operation == "logout":
            assert_cookie_cleared(retried)
            assert app.state.session_store.get(session_id) is None


@pytest.mark.parametrize("path", ["/api/v1/auth/logout", CONVERSATIONS])
def test_write_requires_origin_and_current_csrf(settings: Settings, path: str) -> None:
    backend = MockLocalHub()
    app = create_app(settings, transport=httpx.MockTransport(backend))
    with TestClient(app, base_url=ORIGIN) as client:
        first_csrf = login(client).json()["csrfToken"]
        csrf = login(client).json()["csrfToken"]
        for headers in (
            {"X-CSRF-Token": csrf},
            {"Origin": ORIGIN},
            write_headers("wrong"),
            write_headers(first_csrf),
            {**write_headers(csrf), "Origin": "null"},
            [(b"Origin", ORIGIN.encode()), (b"X-CSRF-Token", b"\xe9")],
        ):
            assert client.post(path, headers=headers).status_code == 403
        assert backend.calls == [("POST", "/api/auth/login")] * 2


@pytest.mark.parametrize(("upstream_status", "status"), [(200, 204), (401, 401)])
def test_logout_clears_local_session(settings: Settings, upstream_status: int, status: int) -> None:
    backend = MockLocalHub()
    backend.outcomes["logout"] = upstream_status
    app = create_app(settings, transport=httpx.MockTransport(backend))
    with TestClient(app, base_url=ORIGIN) as client:
        headers = write_headers(login(client).json()["csrfToken"])
        session_id = client.cookies[SESSION_COOKIE_NAME]
        response = client.post("/api/v1/auth/logout", headers=headers)
        assert response.status_code == status
        if status == 204:
            assert not response.content
            assert TOKEN_A in backend.revoked
        assert_cookie_cleared(response)
        assert SESSION_COOKIE_NAME not in client.cookies
        assert app.state.session_store.get(session_id) is None
        assert client.get("/api/v1/auth/me").status_code == 401
        assert client.get("/api/v1/auth/me", headers=old_cookie(session_id)).status_code == 401
        assert backend.calls == [("POST", "/api/auth/login"), ("POST", "/api/auth/logout")]


def test_conversations_order_owner_and_restart(
    settings: Settings, monkeypatch: pytest.MonkeyPatch
) -> None:
    # 两条消息使用相同时间，详情必须用 rowid 保持写入顺序。
    times = iter((
        "2026-11-28T10:00:00.000000+00:00",
        "2026-11-28T10:00:00.000001+00:00",
        "2026-11-28T10:00:00.000002+00:00",
        "2026-11-28T10:00:00.000002+00:00",
    ))
    monkeypatch.setattr(conversations, "_utc_now", lambda: next(times))
    backend = MockLocalHub()
    transport = httpx.MockTransport(backend)
    app1 = create_app(settings, transport=transport)
    with TestClient(app1, base_url=ORIGIN) as client:
        headers = write_headers(login(client).json()["csrfToken"])
        session_id = client.cookies[SESSION_COOKIE_NAME]
        first = client.post(CONVERSATIONS, headers=headers)
        second = client.post(CONVERSATIONS, headers=headers)
        assert first.status_code == second.status_code == 201
        older, newer = first.json(), second.json()
        assert set(older) == {"conversationId", "createdAt", "updatedAt"}
        assert older["createdAt"] == older["updatedAt"]
        assert client.get(CONVERSATIONS).json() == {"items": [newer, older]}
        path = f"{CONVERSATIONS}/{older['conversationId']}"
        assert client.get(path).json() == {**older, "messages": []}

        store: ConversationStore = app1.state.conversation_store
        assert client.portal is not None
        question = client.portal.call(
            store.append_message, older["conversationId"], str(USER_A), "user", "你好"
        )
        answer = client.portal.call(
            store.append_message, older["conversationId"], str(USER_A), "assistant", "您好"
        )
        older["updatedAt"] = answer["createdAt"]
        expected_detail = {**older, "messages": [question, answer]}
        assert client.get(CONVERSATIONS).json() == {"items": [older, newer]}
        detail = client.get(path)
        assert detail.status_code == 200
        assert detail.json() == expected_detail
        assert backend.calls == [("POST", "/api/auth/login")] + [("GET", "/api/auth/me")] * 6

        client.cookies.clear()
        assert login(client, EMAIL_B).json()["userId"] == str(USER_B)
        assert client.get(CONVERSATIONS).json() == {"items": []}
        forbidden = client.get(path)
        missing = client.get(f"{CONVERSATIONS}/missing")
        assert forbidden.status_code == missing.status_code == 404
        assert forbidden.content == missing.content

    assert settings.agent_sqlite_path.is_file()
    with pytest.raises(ValueError, match="Connection closed"):
        asyncio.run(store.list_conversations(str(USER_A)))
    app2 = create_app(settings, transport=transport)
    with TestClient(app2, base_url=ORIGIN) as client:
        calls_before = len(backend.calls)
        expired = client.get(path, headers=old_cookie(session_id))
        assert expired.status_code == 401
        assert_cookie_cleared(expired)
        assert len(backend.calls) == calls_before
        assert login(client).status_code == 200
        assert client.get(CONVERSATIONS).json() == {"items": [older, newer]}
        assert client.get(path).json() == expected_detail


def test_append_checks_owner_rolls_back_and_serializes_writes(settings: Settings) -> None:
    app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()))

    async def exercise_store(store: ConversationStore) -> None:
        owner = str(USER_A)
        summary = await store.create_conversation(owner)
        conversation_id = summary["conversationId"]
        with pytest.raises(ConversationNotFoundError):
            await store.append_message(conversation_id, str(USER_B), "user", "越权")
        with pytest.raises(aiosqlite.IntegrityError):
            await store.append_message(conversation_id, owner, cast(MessageRole, "tool"), "非法角色")
        assert await store.get_conversation_detail(conversation_id, owner) == {
            **summary, "messages": [],
        }

        first, second = await asyncio.gather(
            store.append_message(conversation_id, owner, "user", "第一条"),
            store.append_message(conversation_id, owner, "assistant", "第二条"),
        )
        assert await store.get_conversation_detail(conversation_id, owner) == {
            **summary, "updatedAt": second["createdAt"], "messages": [first, second],
        }

    with TestClient(app, base_url=ORIGIN) as client:
        assert client.portal is not None
        client.portal.call(exercise_store, app.state.conversation_store)
