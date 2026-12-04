import asyncio
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from time import perf_counter
from typing import Literal, TypedDict

import aiosqlite
import httpx
from fastapi import FastAPI, Request, Response
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

from app.agent.graph import ChatModel, build_agent_graph
from app.api import actions, auth, conversations
from app.auth.session_store import SessionStore
from app.clients.localhub import LocalHubClient
from app.config import Settings
from app.rag import AsyncRulesRetriever, RuleSearcher
from app.storage.conversations import ConversationStore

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
    rule_searcher: RuleSearcher | None = None,
) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        config = settings if settings is not None else Settings()
        config.agent_sqlite_path.parent.mkdir(parents=True, exist_ok=True)
        # 启动时创建连接池，关闭服务时统一释放。trust_env=False 表示回环地址直连本机服务。
        async with (
            httpx.AsyncClient(
                base_url=str(config.localhub_base_url),
                timeout=config.request_timeout_seconds,
                trust_env=False,
                transport=transport,
            ) as client,
            aiosqlite.connect(config.agent_sqlite_path) as database,
            aiosqlite.connect(config.agent_sqlite_path) as checkpoint_database,
        ):
            store = ConversationStore(database)
            await store.initialize()
            # 消息和图检查点共用文件，分别管理连接和事务。
            async with checkpoint_database.executescript(
                "PRAGMA busy_timeout=5000; PRAGMA journal_mode=WAL;"
            ):
                pass
            app.state.settings = config
            app.state.http_client = client
            app.state.session_store = SessionStore()
            app.state.localhub_client = LocalHubClient(client)
            app.state.conversation_store = store
            app.state.agent_graph = build_agent_graph(
                AsyncSqliteSaver(checkpoint_database), config, chat_model
            )
            app.state.active_conversations = set()
            default_retriever = AsyncRulesRetriever(config) if rule_searcher is None else None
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
