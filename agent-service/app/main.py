import asyncio
import hashlib
import os
from collections.abc import AsyncIterator
from contextlib import aclosing, asynccontextmanager
from pathlib import Path
from time import perf_counter
from typing import Literal, TypedDict

import aiosqlite
import httpx
from fastapi import FastAPI, Request, Response
from fastapi.responses import FileResponse, RedirectResponse
from fastapi.staticfiles import StaticFiles
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver
from starlette.datastructures import Headers
from starlette.staticfiles import NotModifiedResponse
from starlette.types import Scope

from app.agent.graph import ChatModel, build_agent_graph
from app.agent.title_generator import TitleModel, build_default_title_model
from app.api import actions, auth, conversations, internal_rules
from app.auth.session_store import SessionStore
from app.clients.localhub import LocalHubClient
from app.clients.rule_snapshot import RuleSnapshotClient
from app.config import Settings
from app.rag import HybridRulesRetriever, RuleSearcher
from app.rag.snapshot import ManagedRuleSnapshotStore
from app.rag.sync import RuleSyncCoordinator
from app.storage.conversations import ConversationStore

STATIC_DIR = Path(__file__).resolve().parents[1] / "static"

STATIC_MEDIA_TYPES = {
    ".js": "text/javascript; charset=utf-8",
    ".mjs": "text/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".html": "text/html; charset=utf-8",
    ".svg": "image/svg+xml",
    ".woff2": "font/woff2",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".png": "image/png",
}


class NoCacheStaticFiles(StaticFiles):
    def file_response(
        self,
        full_path: str | os.PathLike[str],
        stat_result: os.stat_result,
        scope: Scope,
        status_code: int = 200,
    ) -> Response:
        request_headers = Headers(scope=scope)
        media_type = STATIC_MEDIA_TYPES.get(Path(full_path).suffix.lower())
        response = FileResponse(
            full_path,
            status_code=status_code,
            stat_result=stat_result,
            media_type=media_type,
        )
        if media_type is not None:
            # 显式固定静态资源 MIME 并编入 ETag，避免 Windows 注册表把 .js 映射为 text/plain，
            # 同时防止浏览器旧缓存命中 304 后继续沿用错误的 Content-Type。
            etag_base = f"{stat_result.st_mtime}-{stat_result.st_size}-{media_type}"
            response.headers["etag"] = (
                f'"{hashlib.md5(etag_base.encode(), usedforsecurity=False).hexdigest()}"'
            )
            response.headers["content-type"] = media_type
        response.headers["cache-control"] = "no-cache"
        if self.is_not_modified(response.headers, request_headers):
            return NotModifiedResponse(response.headers)
        return response

# TypedDict 强约束，有且仅有这三个键
class DependencyStatus(TypedDict):
    status: Literal["ok", "unreachable", "timeout", "http_error"] # Literal 限制四选一
    status_code: int | None
    elapsed_ms: float


# 发送GET请求，判断能否连接至当前URL
async def probe(client: httpx.AsyncClient, url: str) -> DependencyStatus:
    start = perf_counter()
    status_code = None
    status: Literal["ok", "unreachable", "timeout", "http_error"]
    try:
        response = await client.get(url)
        status_code = response.status_code
        status = "ok" if response.is_success else "http_error"
    except httpx.TimeoutException:
        status = "timeout"
    except httpx.RequestError:
        status = "unreachable"

    return {
        "status": status,
        "status_code": status_code,
        "elapsed_ms": round((perf_counter() - start) * 1000, 2),
    }


def create_app(
    settings: Settings | None = None,
    *,
    transport: httpx.AsyncBaseTransport | None = None,
    chat_model: ChatModel | None = None,
    title_model: TitleModel | None = None,
    rule_searcher: RuleSearcher | None = None,
) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        config = settings if settings is not None else Settings()
        config.agent_sqlite_path.parent.mkdir(parents=True, exist_ok=True)
        snapshots = ManagedRuleSnapshotStore()
        # 启动时创建连接池，关闭服务时统一释放。trust_env=False 表示回环地址直连本机服务
        async with (
            httpx.AsyncClient(
                base_url=str(config.localhub_base_url),
                timeout=config.request_timeout_seconds,
                trust_env=False,
                transport=transport,
            ) as client,
            aclosing(RuleSnapshotClient(config, snapshots, transport=transport)) as snapshot_client,
            aclosing(RuleSyncCoordinator(config, snapshots)) as rule_sync,
            aiosqlite.connect(config.agent_sqlite_path) as database,
            aiosqlite.connect(config.agent_sqlite_path) as checkpoint_database,
        ):
            store = ConversationStore(database)
            await store.initialize()
            # 消息和图检查点共用文件，分别管理连接和事务
            async with checkpoint_database.executescript(
                "PRAGMA busy_timeout=5000; PRAGMA journal_mode=WAL;"
            ):
                pass
            app.state.settings = config
            app.state.rule_sync = rule_sync
            app.state.http_client = client
            app.state.session_store = SessionStore()
            app.state.localhub_client = LocalHubClient(client)
            app.state.conversation_store = store
            app.state.agent_graph = build_agent_graph(
                AsyncSqliteSaver(checkpoint_database), config, chat_model
            )
            app.state.title_model = (
                title_model
                if title_model is not None
                else (build_default_title_model(config) if chat_model is None else None)
            )
            app.state.active_conversations = set()
            default_retriever = (
                HybridRulesRetriever(config, snapshot_client=snapshot_client) if rule_searcher is None else None
            )
            app.state.rule_searcher = default_retriever if rule_searcher is None else rule_searcher
            try:
                yield
            finally:
                if default_retriever is not None:
                    await default_retriever.aclose()

    app = FastAPI(lifespan=lifespan)
    app.include_router(auth.router)
    app.include_router(conversations.router)
    app.include_router(actions.router)
    app.include_router(internal_rules.router)
    static_files = NoCacheStaticFiles(directory=STATIC_DIR)
    app.mount("/static", static_files, name="static")
    app.mount("/assistant/static", static_files, name="assistant-static")

    @app.get("/")
    async def index() -> FileResponse:
        return FileResponse(STATIC_DIR / "index.html", headers={"Cache-Control": "no-store"})

    @app.get("/assistant")
    async def assistant_redirect() -> RedirectResponse:
        return RedirectResponse(url="/assistant/", status_code=307, headers={"Cache-Control": "no-store"})

    @app.get("/assistant/")
    async def assistant_index() -> FileResponse:
        return FileResponse(STATIC_DIR / "index.html", headers={"Cache-Control": "no-store"})

    @app.get("/health")
    async def health(request: Request) -> dict[str, str | dict[str, str | bool]]:
        config: Settings = request.app.state.settings
        return {"status": "ok", "config": config.safe_summary()}

    @app.get("/health/dependencies")
    async def health_dependencies(
        request: Request, response: Response
    ) -> dict[str, str | dict[str, DependencyStatus]]:
        config: Settings = request.app.state.settings
        client: httpx.AsyncClient = request.app.state.http_client
        localhub, qdrant = await asyncio.gather(
            probe(client, "/actuator/health"),
            probe(client, f"{str(config.qdrant_url).rstrip('/')}/readyz"),
        )
        ready = localhub["status"] == qdrant["status"] == "ok"
        if not ready:
            response.status_code = 503
        return {
            "status": "ok" if ready else "degraded",
            "dependencies": {"localhub": localhub, "qdrant": qdrant},
        }

    return app


app = create_app()
