import asyncio
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from datetime import UTC, datetime
from typing import Literal, TypedDict
from uuid import uuid4

import aiosqlite
import anyio


MessageRole = Literal["user", "assistant"]


class ConversationSummary(TypedDict):
    conversationId: str
    createdAt: str
    updatedAt: str


class MessageItem(TypedDict):
    messageId: str
    role: MessageRole
    content: str
    createdAt: str


class ConversationDetail(ConversationSummary):
    messages: list[MessageItem]


class ConversationNotFoundError(LookupError):
    pass


def _summary(row: aiosqlite.Row) -> ConversationSummary:
    return ConversationSummary(
        conversationId=row["conversation_id"],
        createdAt=row["created_at"],
        updatedAt=row["updated_at"],
    )


def _utc_now() -> str:
    # 固定小数位，让 SQLite 字符串排序与时间排序一致。
    return datetime.now(UTC).isoformat(timespec="microseconds")


class ConversationStore:
    def __init__(self, connection: aiosqlite.Connection) -> None:
        self._db = connection
        self._db.row_factory = aiosqlite.Row # 对数据库的数据包装，之后可以像字典一样按列名取值
        self._lock = asyncio.Lock()

    async def initialize(self) -> None:
        # 普通 SQLite 索引已隐含 rowid，可保证同一时间的消息顺序。
        # journal_mode 获取或设置控制日志文件如何存储和处理，WAL模式下写操作会先到.wal文件，数据库读写分离
        # foreign_keys 是否启用外键约束
        async with self._db.executescript("""
            PRAGMA busy_timeout=5000;
            PRAGMA journal_mode=WAL; 
            PRAGMA foreign_keys=ON;

            CREATE TABLE IF NOT EXISTS conversations (
                conversation_id TEXT PRIMARY KEY,
                owner_user_id TEXT NOT NULL,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_conversations_owner_updated
                ON conversations (owner_user_id, updated_at DESC, conversation_id DESC);

            CREATE TABLE IF NOT EXISTS conversation_messages (
                message_id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL REFERENCES conversations(conversation_id) ON DELETE CASCADE,
                role TEXT NOT NULL CHECK (role IN ('user', 'assistant')),
                content TEXT NOT NULL,
                created_at TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_messages_conversation_created
                ON conversation_messages (conversation_id, created_at ASC);
        """):
            pass

    @asynccontextmanager
    async def _write_transaction(self) -> AsyncIterator[None]:
        # 同一连接上的读写共用锁，避免其他协程读到尚未提交的修改。
        async with self._lock:
            try:
                yield
                await self._db.commit()
            except BaseException:
                # 请求取消时也可能已有 SQL 入队，需要回滚后再释放锁。
                with anyio.CancelScope(shield=True):
                    await self._db.rollback()
                raise

    # 创建新会话            
    async def create_conversation(self, owner_user_id: str) -> ConversationSummary:
        conversation_id = str(uuid4())
        async with self._write_transaction():
            created_at = _utc_now()
            async with self._db.execute(
                """
                INSERT INTO conversations (conversation_id, owner_user_id, created_at, updated_at)
                VALUES (?, ?, ?, ?)
                """,
                (conversation_id, owner_user_id, created_at, created_at),
            ):
                pass
        return ConversationSummary(
            conversationId=conversation_id, createdAt=created_at, updatedAt=created_at
        )
    
    # 列出所有会话记录
    async def list_conversations(self, owner_user_id: str) -> list[ConversationSummary]:
        async with self._lock:
            rows = await self._db.execute_fetchall(
                """
                SELECT conversation_id, created_at, updated_at FROM conversations
                WHERE owner_user_id = ?
                ORDER BY updated_at DESC, conversation_id DESC
                """,
                (owner_user_id,),
            )
        return [_summary(row) for row in rows]

    # 判断是否是本人的会话
    async def owns_conversation(self, conversation_id: str, owner_user_id: str) -> bool:
        async with self._lock:
            async with self._db.execute(
                """
                SELECT 1 FROM conversations 
                WHERE conversation_id = ? 
                    AND owner_user_id = ?
                """,
                (conversation_id, owner_user_id),
            ) as cursor:
                return await cursor.fetchone() is not None
    
    # 获取会话的详细历史消息
    async def get_conversation_detail(
        self, conversation_id: str, owner_user_id: str
    ) -> ConversationDetail | None:
        async with self._lock:
            async with self._db.execute(
                """
                SELECT conversation_id, created_at, updated_at 
                FROM conversations
                WHERE conversation_id = ? 
                    AND owner_user_id = ?
                """,
                (conversation_id, owner_user_id),
            ) as cursor:
                conversation = await cursor.fetchone()

            if conversation is None:
                return None

            rows = await self._db.execute_fetchall(
                """
                SELECT message_id, role, content, created_at 
                FROM conversation_messages
                WHERE conversation_id = ?
                ORDER BY created_at ASC, rowid ASC
                """,
                (conversation_id,),
            )
        messages = [
            MessageItem(
                messageId=row["message_id"],
                role=row["role"],
                content=row["content"],
                createdAt=row["created_at"],
            )
            for row in rows
        ]
        return ConversationDetail(**_summary(conversation), messages=messages)

    # 添加对话中的新消息
    async def append_message(
        self,
        conversation_id: str,
        owner_user_id: str,
        role: MessageRole,
        content: str,
        *,
        message_id: str | None = None,
    ) -> MessageItem:
        if message_id is None:
            message_id = str(uuid4())
        async with self._write_transaction():
            created_at = _utc_now()
            async with self._db.execute(
                """
                UPDATE conversations 
                SET updated_at = ?
                WHERE conversation_id = ? 
                    AND owner_user_id = ?
                """,
                (created_at, conversation_id, owner_user_id),
            ) as cursor:
                if cursor.rowcount == 0:
                    raise ConversationNotFoundError("会话不存在")
            async with self._db.execute(
                """
                INSERT INTO conversation_messages
                    (message_id, conversation_id, role, content, created_at)
                VALUES (?, ?, ?, ?, ?)
                """,
                (message_id, conversation_id, role, content, created_at),
            ):
                pass
        return MessageItem(messageId=message_id, role=role, content=content, createdAt=created_at)
