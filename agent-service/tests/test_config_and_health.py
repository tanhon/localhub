from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient
from pydantic import SecretStr

from app.config import Settings
from app.main import create_app


def test_health_returns_only_safe_config(tmp_path: Path) -> None:
    secret = "unit-test-secret"
    config = Settings(
        _env_file=None,
        dashscope_api_key=SecretStr(secret),
        agent_sqlite_path=tmp_path / "test.sqlite3",
    )

    def forbidden_request(request: httpx.Request) -> httpx.Response:
        pytest.fail(f"/health made an upstream request to {request.url.path}")

    app = create_app(config, transport=httpx.MockTransport(forbidden_request))
    with TestClient(app) as client:
        response = client.get("/health")
        upstream = app.state.http_client
        assert not upstream.is_closed

    assert upstream.is_closed
    assert response.status_code == 200
    assert response.json() == {"status": "ok", "config": config.safe_summary()}
    assert response.json()["config"]["dashscope_api_key_configured"] is True
    assert "dashscope_api_key" not in config.safe_summary()
    assert "dashscope_api_key" not in config.model_dump()
    assert secret not in repr(config)
    assert secret not in config.model_dump_json()
    assert secret not in response.text


def test_environment_overrides_dotenv(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    dotenv = tmp_path / ".env"
    dotenv.write_text(
        'LLM_MODEL=model-from-dotenv\nALLOWED_ORIGINS=["http://127.0.0.1:9000"]\n',
        encoding="utf-8",
    )
    monkeypatch.setenv("LLM_MODEL", "model-from-environment")
    monkeypatch.delenv("ALLOWED_ORIGINS", raising=False)

    config = Settings(_env_file=dotenv, agent_sqlite_path=tmp_path / "test.sqlite3")

    assert config.llm_model == "model-from-environment"
    assert config.allowed_origins == ["http://127.0.0.1:9000"]
    assert config.agent_sqlite_path == tmp_path / "test.sqlite3"


@pytest.mark.parametrize(
    ("qdrant_outcome", "qdrant_status", "qdrant_code"),
    [
        (200, "ok", 200),
        (503, "http_error", 503),
        ("timeout", "timeout", None),
        ("unreachable", "unreachable", None),
    ],
    ids=["all-ready", "qdrant-503", "qdrant-timeout", "qdrant-unreachable"],
)
def test_dependency_health(
    tmp_path: Path,
    qdrant_outcome: int | str,
    qdrant_status: str,
    qdrant_code: int | None,
) -> None:
    config = Settings(
        _env_file=None,
        localhub_base_url="http://localhub.test",
        qdrant_url="http://qdrant.test",
        agent_sqlite_path=tmp_path / "test.sqlite3",
    )
    calls: list[tuple[str, str]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        assert request.method == "GET"
        assert "authorization" not in request.headers
        target = (request.url.host, request.url.path)
        calls.append(target)
        if target == ("localhub.test", "/actuator/health"):
            return httpx.Response(200)
        assert target == ("qdrant.test", "/readyz")
        if qdrant_outcome == "timeout":
            raise httpx.ReadTimeout("mock timeout", request=request)
        if qdrant_outcome == "unreachable":
            raise httpx.ConnectError("mock connection refused", request=request)
        assert isinstance(qdrant_outcome, int)
        return httpx.Response(qdrant_outcome)

    app = create_app(config, transport=httpx.MockTransport(handler))
    with TestClient(app) as client:
        response = client.get("/health/dependencies")

    assert sorted(calls) == [("localhub.test", "/actuator/health"), ("qdrant.test", "/readyz")]
    ready = qdrant_status == "ok"
    assert response.status_code == (200 if ready else 503)
    payload = response.json()
    assert payload["status"] == ("ok" if ready else "degraded")
    dependencies = payload["dependencies"]
    for dependency in dependencies.values():
        assert set(dependency) == {"status", "status_code", "elapsed_ms"}
        assert isinstance(dependency["elapsed_ms"], (int, float))
        assert dependency["elapsed_ms"] >= 0
    assert dependencies["localhub"]["status"] == "ok"
    assert dependencies["localhub"]["status_code"] == 200
    assert dependencies["qdrant"]["status"] == qdrant_status
    assert dependencies["qdrant"]["status_code"] == qdrant_code
