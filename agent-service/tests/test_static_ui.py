import hashlib
import mimetypes
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import STATIC_DIR, create_app

REPO_ROOT = Path(__file__).resolve().parents[2]
DESIGN_TOKENS_PATH = REPO_ROOT / "docs" / "design" / "tokens.css"

EXPECTED_STATIC_ASSETS = [
    ("/static/tokens.css", "text/css"),
    ("/static/styles.css", "text/css"),
    ("/static/app.js", "text/javascript"),
    ("/static/api.js", "text/javascript"),
    ("/static/sse.js", "text/javascript"),
    ("/static/dom.js", "text/javascript"),
    ("/static/render.js", "text/javascript"),
    ("/static/storage.js", "text/javascript"),
    ("/static/assets/fonts/bricolage-grotesque-latin-wght-normal.woff2", "font/woff2"),
    ("/static/assets/fonts/plus-jakarta-sans-latin-wght-normal.woff2", "font/woff2"),
    ("/static/assets/fonts/jetbrains-mono-latin-wght-normal.woff2", "font/woff2"),
    ("/static/assets/auth-side.jpg", "image/jpeg"),
]

FORBIDDEN_JS_SINKS = (
    "innerHTML",
    "outerHTML",
    "insertAdjacentHTML",
    "document.write",
    "eval(",
    "new Function",
    "localStorage",
)

FORBIDDEN_STORAGE_KEYWORDS = (
    "csrf",
    "token",
    "password",
    "cookie",
)


def _offline_client(tmp_path: Path) -> TestClient:
    config = Settings(
        _env_file=None,
        agent_sqlite_path=tmp_path / "static_ui_test.sqlite3",
    )

    def forbidden_request(request: httpx.Request) -> httpx.Response:
        pytest.fail(f"Static UI route made unexpected upstream call to {request.url}")

    app = create_app(config, transport=httpx.MockTransport(forbidden_request))
    return TestClient(app)


def test_index_html_served_with_no_store_and_core_shell(tmp_path: Path) -> None:
    with _offline_client(tmp_path) as client:
        response = client.get("/")

    assert response.status_code == 200
    assert response.headers["content-type"].startswith("text/html")
    assert response.headers.get("cache-control") == "no-store"

    html = response.text
    assert 'lang="zh-CN"' in html
    assert "lh-skip-link" in html
    assert "/static/tokens.css" in html
    assert "/static/styles.css" in html
    assert "/static/app.js" in html
    assert "fonts.googleapis.com" not in html


def test_static_tokens_css_matches_design_tokens_byte_for_byte(tmp_path: Path) -> None:
    assert DESIGN_TOKENS_PATH.is_file()
    expected_bytes = DESIGN_TOKENS_PATH.read_bytes()

    with _offline_client(tmp_path) as client:
        response = client.get("/static/tokens.css")

    assert response.status_code == 200
    assert response.headers.get("cache-control") == "no-cache"
    assert response.content == expected_bytes


@pytest.mark.parametrize(("asset_path", "expected_mime"), EXPECTED_STATIC_ASSETS)
def test_all_static_assets_served_with_no_cache(
    tmp_path: Path, asset_path: str, expected_mime: str
) -> None:
    with _offline_client(tmp_path) as client:
        response = client.get(asset_path)

    assert response.status_code == 200
    assert response.headers.get("cache-control") == "no-cache"
    assert response.headers.get("content-type", "").startswith(expected_mime)
    assert len(response.content) > 0


def test_static_js_mime_immune_to_windows_text_plain_registry(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(mimetypes, "guess_type", lambda *_args, **_kwargs: ("text/plain", None))

    with _offline_client(tmp_path) as client:
        response = client.get("/static/app.js")

    assert response.status_code == 200
    assert response.headers.get("content-type", "").startswith("text/javascript")


def test_static_js_etag_invalidates_stale_starlette_etag_cache(tmp_path: Path) -> None:
    app_js = STATIC_DIR / "app.js"
    stat_result = app_js.stat()
    legacy_etag_base = f"{stat_result.st_mtime}-{stat_result.st_size}"
    legacy_etag = f'"{hashlib.md5(legacy_etag_base.encode(), usedforsecurity=False).hexdigest()}"'

    with _offline_client(tmp_path) as client:
        first = client.get("/static/app.js")
        assert first.status_code == 200
        assert first.headers.get("content-type") == "text/javascript; charset=utf-8"
        current_etag = first.headers["etag"]
        assert current_etag != legacy_etag

        busted = client.get(
            "/static/app.js",
            headers={
                "If-None-Match": legacy_etag,
                "If-Modified-Since": first.headers["last-modified"],
            },
        )
        assert busted.status_code == 200
        assert busted.headers.get("content-type") == "text/javascript; charset=utf-8"
        assert busted.headers.get("cache-control") == "no-cache"

        revalidated = client.get(
            "/static/app.js",
            headers={"If-None-Match": current_etag},
        )
        assert revalidated.status_code == 304
        assert revalidated.headers.get("cache-control") == "no-cache"
        assert revalidated.headers.get("etag") == current_etag


def test_js_static_security_and_credential_isolation_gates() -> None:
    js_files = sorted(STATIC_DIR.glob("*.js"))
    assert len(js_files) >= 6

    for js_file in js_files:
        content = js_file.read_text(encoding="utf-8")
        for forbidden in FORBIDDEN_JS_SINKS:
            assert forbidden not in content, f"{js_file.name} must not contain {forbidden!r}"

        if js_file.name == "storage.js":
            assert "sessionStorage" in content
            assert "localhub_agent_action_refs_v1" in content
            lowered = content.lower()
            for keyword in FORBIDDEN_STORAGE_KEYWORDS:
                assert keyword not in lowered, f"storage.js must not reference {keyword!r}"
        else:
            assert "sessionStorage" not in content, f"Only storage.js may use sessionStorage ({js_file.name})"

        assert "window.csrf" not in content
        assert "globalThis.csrf" not in content

    styles = (STATIC_DIR / "styles.css").read_text(encoding="utf-8")
    assert "fonts.googleapis.com" not in styles
    assert "outline: none" not in styles
    assert "./assets/fonts/bricolage-grotesque-latin-wght-normal.woff2" in styles
    assert "./assets/fonts/plus-jakarta-sans-latin-wght-normal.woff2" in styles
    assert "./assets/fonts/jetbrains-mono-latin-wght-normal.woff2" in styles


def test_assistant_integrated_mount_and_redirect(tmp_path: Path) -> None:
    with _offline_client(tmp_path) as client:
        redirect = client.get("/assistant", follow_redirects=False)
        assert redirect.status_code == 307
        assert redirect.headers.get("location") == "/assistant/"
        assert redirect.headers.get("cache-control") == "no-store"

        page = client.get("/assistant/")
        assert page.status_code == 200
        assert page.headers["content-type"].startswith("text/html")
        assert page.headers.get("cache-control") == "no-store"
        assert './static/app.js' in page.text

        for asset_path, expected_mime in (
            ("/assistant/static/app.js", "text/javascript"),
            ("/assistant/static/styles.css", "text/css"),
            ("/assistant/static/assets/fonts/bricolage-grotesque-latin-wght-normal.woff2", "font/woff2"),
        ):
            res = client.get(asset_path)
            assert res.status_code == 200
            assert res.headers.get("cache-control") == "no-cache"
            assert res.headers.get("content-type", "").startswith(expected_mime)


def test_user_facing_knowledge_and_prompt_avoid_backend_enum_jargon() -> None:
    knowledge_dir = STATIC_DIR.parent / "knowledge"
    forbidden_enums = (
        "CONFIRMED",
        "WAITING",
        "CANCELLED",
        "COMPLETED",
        "SUCCESS",
        "FAILED",
        "EXPIRED",
        "PENDING",
        "SUCCEEDED",
        "REJECTED",
        "SCHEDULED",
        "PUBLISHED",
    )
    for md_file in sorted(knowledge_dir.glob("*.md")):
        content = md_file.read_text(encoding="utf-8")
        for enum_name in forbidden_enums:
            assert enum_name not in content, f"{md_file.name} should not expose backend enum {enum_name!r}"

    prompt_source = (STATIC_DIR.parent / "app" / "agent" / "prompts.py").read_text(encoding="utf-8")
    assert "严禁在给用户的回复中露出任何后端英文状态码" in prompt_source


def test_static_ui_ux_regression_guards() -> None:
    dom_js = (STATIC_DIR / "dom.js").read_text(encoding="utf-8")
    render_js = (STATIC_DIR / "render.js").read_text(encoding="utf-8")
    app_js = (STATIC_DIR / "app.js").read_text(encoding="utf-8")
    index_html = (STATIC_DIR / "index.html").read_text(encoding="utf-8")

    # 1. Ordered list preserves explicit numbers across interleaved bullets
    assert "listNode.start = num" in dom_js
    assert "li.value = num" in dom_js
    assert "lh-prose__sublist" in dom_js

    # 2. Confirmation card defers full reveal until streaming completes
    assert "lh-card-pending-hint" in render_js
    assert "lh-confirm-card--reveal" in render_js
    assert 'data-live-card-hint="true"' in render_js or "liveCardHint" in render_js

    # 3. Completed conversation reminder badges (clear once viewed) & toast region
    assert 'id="toast-region"' in index_html
    assert "lh-conv-badge--unread" in render_js
    assert "lh-conv-badge--done" not in render_js
    assert "unreadCompletedIds" in app_js
    assert "showCompletionToast" in app_js

    # 4. Turn-anchored confirmation cards (persisted via server actionRefs) & right-side conversation minimap
    storage_js = (STATIC_DIR / "storage.js").read_text(encoding="utf-8")
    assert "getActionRefs" in storage_js
    assert "messageId" in storage_js
    assert "serverActionRefs" in app_js
    assert "getCombinedActionRefs" in app_js
    assert "resolveAnchorMessageIdForAction" in app_js
    assert 'id="turn-minimap"' in index_html
    assert "renderTurnMinimap" in render_js
    assert "lh-minimap-dot" in render_js

    # 5. Rules prompt strictly separates out-of-scope, unavailable KB, and not-covered rules and forbids fake contact info
    prompt_source = (STATIC_DIR.parent / "app" / "agent" / "prompts.py").read_text(encoding="utf-8")
    assert "严格区分以下三种情况" in prompt_source
    assert "严禁编造客服电话" in prompt_source

    # 6. Conversation delete menu, confirm dialog, and defensive state cleanup
    assert 'id="conv-context-menu"' in index_html
    assert 'id="delete-conv-modal"' in index_html
    assert "lh-conv-item__more" in render_js
    assert "lh-conv-item__main" in render_js
    assert "purgeDeletedConversationState" in app_js
    assert "isConversationAlive" in app_js
    assert "clearConversationActionRefs" in storage_js

    # 7. Admin-only trace toggle and collapsible trace panel (Day 10)
    assert 'id="trace-toggle-btn"' in index_html
    assert "renderTracePanel" in render_js
    assert "isAdminUser" in app_js
    assert "syncTraceToggleUi" in app_js
    assert 'eventName === "trace"' in app_js

    # 8. Hot-session EXECUTING short polling and UNKNOWN retry-confirm (P1-B)
    assert "重试确认" in render_js
    assert "scheduleActionPoll" in app_js
    assert "clearAllActionPolls" in app_js
    assert 'current.status === "UNKNOWN"' in app_js
