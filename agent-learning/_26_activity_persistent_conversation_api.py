import asyncio
import os
from collections import defaultdict
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

from _25_activity_conversation_api import build_conversation_graph, router


@asynccontextmanager
async def open_conversation_graph(app: FastAPI, database_path: str) -> AsyncIterator[None]:
    async with AsyncSqliteSaver.from_conn_string(database_path) as checkpointer:
        await checkpointer.setup()
        app.state.conversation_graph = build_conversation_graph(checkpointer)
        app.state.conversation_locks = defaultdict(asyncio.Lock)
        yield


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncIterator[None]:
    default_path = Path(__file__).with_name("activity_conversations.sqlite3")
    database_path = os.getenv("LOCALHUB_LEARNING_CHECKPOINT_DB", str(default_path))
    async with open_conversation_graph(app, database_path):
        yield


app = FastAPI(title="LocalHub 会话持久化练习", lifespan=lifespan)
app.include_router(router)
