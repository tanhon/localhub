import asyncio
import json
import re
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from datetime import UTC, datetime
from typing import Literal, NotRequired, TypedDict
from uuid import uuid4

import aiosqlite
import anyio


from app.agent.title_generator import fallback_conversation_title
from app.agent.trace import TurnTrace, sanitize_retrieval


MessageRole = Literal["user", "assistant"]


class ConversationSummary(TypedDict):
    conversationId: str
    title: str | None
    createdAt: str
    updatedAt: str


class MessageItem(TypedDict):
    messageId: str
    role: MessageRole
    content: str
    createdAt: str


class ActionRefItem(TypedDict):
    actionId: str
    messageId: str | None
    createdAt: str


class ConversationDetail(ConversationSummary):
    messages: list[MessageItem]
    actionRefs: list[ActionRefItem]
    traces: NotRequired[list[TurnTrace]]


_CHECKPOINT_ACTION_ID_RE = re.compile(
    rb"actionId.{0,12}([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})" # 字节版本的正则表达式
)


class ConversationNotFoundError(LookupError):
    pass


def _summary(row: aiosqlite.Row) -> ConversationSummary:
    return ConversationSummary(
        conversationId=row["conversation_id"],
        title=row["title"],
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
                title TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                deleted_at TEXT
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

            CREATE TABLE IF NOT EXISTS conversation_actions (
                action_id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL REFERENCES conversations(conversation_id) ON DELETE CASCADE,
                message_id TEXT,
                owner_user_id TEXT NOT NULL,
                created_at TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_conversation_actions_conv_created
                ON conversation_actions (conversation_id, created_at ASC);

            CREATE TABLE IF NOT EXISTS conversation_traces (
                request_id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL REFERENCES conversations(conversation_id) ON DELETE CASCADE,
                message_id TEXT,
                user_message_id TEXT,
                owner_user_id TEXT NOT NULL,
                trace_json TEXT NOT NULL,
                created_at TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_conversation_traces_conv_created
                ON conversation_traces (conversation_id, created_at ASC);
        """):
            pass
        await self._ensure_title_column()
        await self._ensure_deleted_at_column()
        await self._backfill_actions_from_checkpoints()

    async def _ensure_deleted_at_column(self) -> None:
        async with self._lock:
            columns = await self._db.execute_fetchall("PRAGMA table_info(conversations)")
            column_names = {row["name"] for row in columns}
            if "deleted_at" in column_names:
                return
            async with self._db.execute("ALTER TABLE conversations ADD COLUMN deleted_at TEXT"):
                pass
            await self._db.commit()

    async def _ensure_title_column(self) -> None:
        async with self._lock:
            columns = await self._db.execute_fetchall("PRAGMA table_info(conversations)")
            column_names = {row["name"] for row in columns}
            if "title" in column_names:
                return
            async with self._db.execute("ALTER TABLE conversations ADD COLUMN title TEXT"):
                pass
            # 历史库升级时，用每段已有对话的首条用户消息一次性回填简洁标题；空对话保留 NULL
            first_user_rows = await self._db.execute_fetchall(
                """
                SELECT m.conversation_id, m.content
                FROM conversation_messages m
                WHERE m.role = 'user'
                  AND m.rowid = (
                      SELECT m2.rowid
                      FROM conversation_messages m2
                      WHERE m2.conversation_id = m.conversation_id
                        AND m2.role = 'user'
                      ORDER BY m2.created_at ASC, m2.rowid ASC
                      LIMIT 1
                  )
                """
            )
            for row in first_user_rows:
                title = fallback_conversation_title(row["content"])
                async with self._db.execute(
                    """
                    UPDATE conversations
                    SET title = ?
                    WHERE conversation_id = ?
                      AND (title IS NULL OR TRIM(title) = '')
                    """,
                    (title, row["conversation_id"]),
                ):
                    pass
            await self._db.commit()

    async def _backfill_actions_from_checkpoints(self) -> None:
        # 兼容历史库：若 LangGraph 的 writes 表已有确认卡检查点，按会话归属一次性回填 action_id 引用（幂等不覆盖）
        async with self._lock:
            async with self._db.execute(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'writes'"
            ) as cursor:
                if await cursor.fetchone() is None:
                    return
            write_rows = await self._db.execute_fetchall(
                """
                SELECT w.thread_id, w.value, c.owner_user_id, c.updated_at
                FROM writes w
                INNER JOIN conversations c ON c.conversation_id = w.thread_id
                WHERE w.channel = 'turn_confirmation_card'
                  AND c.deleted_at IS NULL
                """
            )
            inserted = False
            seen: set[str] = set()
            for row in write_rows:
                blob = row["value"] # 数据库这列存的是二进制序列化数据
                if not isinstance(blob, (bytes, bytearray)):
                    continue
                for match in _CHECKPOINT_ACTION_ID_RE.finditer(blob):
                    action_id = match.group(1).decode("ascii").lower() # 取出UUID，转为小写字符串
                    if action_id in seen:
                        continue
                    seen.add(action_id)
                    async with self._db.execute(
                        """
                        INSERT OR IGNORE INTO conversation_actions
                            (action_id, conversation_id, message_id, owner_user_id, created_at)
                        VALUES (?, ?, NULL, ?, ?)
                        """,
                        (action_id, row["thread_id"], row["owner_user_id"], row["updated_at"]),
                    ) as cursor:
                        if cursor.rowcount > 0:
                            inserted = True
            if inserted:
                await self._db.commit()

    # 持久化本轮生成的确认卡 ID 与助手消息 ID 的关联，刷新或重开页面后可完整恢复
    async def record_action_ref(
        self,
        conversation_id: str,
        owner_user_id: str,
        action_id: str,
        message_id: str | None = None,
    ) -> None:
        normalized_action_id = action_id.strip().lower()
        if not normalized_action_id:
            return
        async with self._write_transaction():
            async with self._db.execute(
                """
                SELECT 1 FROM conversations
                WHERE conversation_id = ?
                  AND owner_user_id = ?
                  AND deleted_at IS NULL
                """,
                (conversation_id, owner_user_id),
            ) as cursor:
                if await cursor.fetchone() is None:
                    raise ConversationNotFoundError("会话不存在")
            created_at = _utc_now()
            async with self._db.execute(
                """
                INSERT INTO conversation_actions
                    (action_id, conversation_id, message_id, owner_user_id, created_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(action_id) DO 
                UPDATE 
                SET message_id = COALESCE(conversation_actions.message_id, excluded.message_id)
                """,
                (normalized_action_id, conversation_id, message_id, owner_user_id, created_at),
            ):
                pass

    async def list_recent_action_ids(
        self, conversation_id: str, owner_user_id: str, *, limit: int = 3
    ) -> list[str]:
        if limit <= 0:
            return []
        async with self._lock:
            rows = await self._db.execute_fetchall(
                """
                SELECT ca.action_id
                FROM conversation_actions ca
                INNER JOIN conversations c ON c.conversation_id = ca.conversation_id
                WHERE ca.conversation_id = ?
                  AND ca.owner_user_id = ?
                  AND c.owner_user_id = ?
                  AND c.deleted_at IS NULL
                  AND ca.message_id IS NOT NULL
                ORDER BY ca.created_at DESC, ca.rowid DESC
                LIMIT ?
                """,
                (conversation_id, owner_user_id, owner_user_id, limit),
            )
        return [row["action_id"].strip().lower() for row in rows]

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
                INSERT INTO conversations (conversation_id, owner_user_id, title, created_at, updated_at)
                VALUES (?, ?, NULL, ?, ?)
                """,
                (conversation_id, owner_user_id, created_at, created_at),
            ):
                pass
        return ConversationSummary(
            conversationId=conversation_id, title=None, createdAt=created_at, updatedAt=created_at
        )
    
    # 列出所有会话记录
    async def list_conversations(self, owner_user_id: str) -> list[ConversationSummary]:
        async with self._lock:
            rows = await self._db.execute_fetchall(
                """
                SELECT conversation_id, title, created_at, updated_at FROM conversations
                WHERE owner_user_id = ?
                  AND deleted_at IS NULL
                ORDER BY updated_at DESC, conversation_id DESC
                """,
                (owner_user_id,),
            )
        return [_summary(row) for row in rows]

    # 仅在尚无标题且尚未有用户消息时返回 True，确保仅首条消息触发命名
    async def needs_initial_title(self, conversation_id: str, owner_user_id: str) -> bool:
        async with self._lock:
            async with self._db.execute(
                """
                SELECT c.title,
                       EXISTS(
                           SELECT 1 FROM conversation_messages m
                           WHERE m.conversation_id = c.conversation_id
                             AND m.role = 'user'
                       ) AS has_user_message
                FROM conversations c
                WHERE c.conversation_id = ?
                  AND c.owner_user_id = ?
                  AND c.deleted_at IS NULL
                """,
                (conversation_id, owner_user_id),
            ) as cursor:
                row = await cursor.fetchone()
        if row is None:
            return False
        existing_title = (row["title"] or "").strip()
        return not existing_title and not bool(row["has_user_message"])

    # 原子写入首次标题；若已有标题则不覆盖，并返回是否本次写入了新标题
    async def set_title_if_empty(
        self, conversation_id: str, owner_user_id: str, title: str
    ) -> str | None:
        normalized = title.strip()
        if not normalized:
            return None
        async with self._write_transaction():
            async with self._db.execute(
                """
                UPDATE conversations
                SET title = ?
                WHERE conversation_id = ?
                  AND owner_user_id = ?
                  AND deleted_at IS NULL
                  AND (title IS NULL OR TRIM(title) = '')
                """,
                (normalized, conversation_id, owner_user_id),
            ) as cursor:
                updated = cursor.rowcount > 0
        return normalized if updated else None

    # 判断是否是本人的会话
    async def owns_conversation(self, conversation_id: str, owner_user_id: str) -> bool:
        async with self._lock:
            async with self._db.execute(
                """
                SELECT 1 FROM conversations 
                WHERE conversation_id = ? 
                    AND owner_user_id = ?
                    AND deleted_at IS NULL
                """,
                (conversation_id, owner_user_id),
            ) as cursor:
                return await cursor.fetchone() is not None
    
    # 逻辑删除会话
    async def soft_delete_conversation(self, conversation_id: str, owner_user_id: str) -> bool:
        async with self._write_transaction():
            deleted_at = _utc_now()
            async with self._db.execute(
                """
                UPDATE conversations
                SET deleted_at = ?
                WHERE conversation_id = ?
                  AND owner_user_id = ?
                  AND deleted_at IS NULL
                """,
                (deleted_at, conversation_id, owner_user_id),
            ) as cursor:
                return cursor.rowcount > 0

    # 获取会话的详细历史消息
    async def get_conversation_detail(
        self,
        conversation_id: str,
        owner_user_id: str,
        *,
        include_traces: bool = False,
    ) -> ConversationDetail | None:
        async with self._lock:
            async with self._db.execute(
                """
                SELECT conversation_id, title, created_at, updated_at 
                FROM conversations
                WHERE conversation_id = ? 
                    AND owner_user_id = ?
                    AND deleted_at IS NULL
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
            action_rows = await self._db.execute_fetchall(
                """
                SELECT action_id, message_id, created_at
                FROM conversation_actions
                WHERE conversation_id = ?
                  AND owner_user_id = ?
                ORDER BY created_at ASC, rowid ASC
                """,
                (conversation_id, owner_user_id),
            )
            trace_rows = (
                await self._db.execute_fetchall(
                    """
                    SELECT trace_json
                    FROM conversation_traces
                    WHERE conversation_id = ?
                      AND owner_user_id = ?
                    ORDER BY created_at ASC, rowid ASC
                    """,
                    (conversation_id, owner_user_id),
                )
                if include_traces
                else []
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
        action_refs = [
            ActionRefItem(
                actionId=row["action_id"],
                messageId=row["message_id"],
                createdAt=row["created_at"],
            )
            for row in action_rows
        ]
        detail = ConversationDetail(
            **_summary(conversation), messages=messages, actionRefs=action_refs
        )
        if include_traces:
            traces: list[TurnTrace] = []
            for row in trace_rows:
                try:
                    parsed: TurnTrace = json.loads(row["trace_json"])
                    if isinstance(parsed, dict):
                        for tool in parsed.get("tools", []):
                            if isinstance(tool, dict) and "retrieval" in tool:
                                safe = sanitize_retrieval(tool.pop("retrieval"))
                                if tool.get("name") == "search_rules" and safe is not None:
                                    tool["retrieval"] = safe
                        traces.append(parsed)
                except ValueError:
                    continue
            detail["traces"] = traces
        return detail

    # 添加对话中的新消息（可选同事务写入脱敏 Trace）
    async def append_message(
        self,
        conversation_id: str,
        owner_user_id: str,
        role: MessageRole,
        content: str,
        *,
        message_id: str | None = None,
        trace: TurnTrace | None = None,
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
                    AND deleted_at IS NULL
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
            if trace is not None:
                async with self._db.execute(
                    """
                    INSERT OR REPLACE INTO conversation_traces
                        (request_id, conversation_id, message_id, user_message_id, owner_user_id, trace_json, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        trace["requestId"],
                        conversation_id,
                        trace["messageId"],
                        trace["userMessageId"],
                        owner_user_id,
                        json.dumps(trace, ensure_ascii=False),
                        trace["createdAt"],
                    ),
                ):
                    pass
        return MessageItem(messageId=message_id, role=role, content=content, createdAt=created_at)

    # 独立记录失败轮次的脱敏 Trace（无助手消息写入时使用）
    async def record_trace(
        self,
        conversation_id: str,
        owner_user_id: str,
        trace: TurnTrace,
    ) -> None:
        async with self._write_transaction():
            async with self._db.execute(
                """
                SELECT 1 FROM conversations
                WHERE conversation_id = ?
                  AND owner_user_id = ?
                  AND deleted_at IS NULL
                """,
                (conversation_id, owner_user_id),
            ) as cursor:
                if await cursor.fetchone() is None:
                    return
            async with self._db.execute(
                """
                INSERT OR REPLACE INTO conversation_traces
                    (request_id, conversation_id, message_id, user_message_id, owner_user_id, trace_json, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    trace["requestId"],
                    conversation_id,
                    trace["messageId"],
                    trace["userMessageId"],
                    owner_user_id,
                    json.dumps(trace, ensure_ascii=False),
                    trace["createdAt"],
                ),
            ):
                pass
