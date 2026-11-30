import secrets
from dataclasses import dataclass, field
from datetime import UTC, datetime


SESSION_COOKIE_NAME = "localhub_agent_session"


# dataclass装饰器会自动生成构造器和比较，frozen=True 只读不可改
@dataclass(frozen=True)
class AuthSession:
    access_token: str = field(repr=False)
    csrf_token: str = field(repr=False)
    expires_at: datetime


class SessionStore:
    def __init__(self) -> None:
        self._sessions: dict[str, AuthSession] = {}

    def create(
        self,
        access_token: str,
        expires_at: datetime,
        replace_session_id: str | None = None,
    ) -> tuple[str, AuthSession]:
        if expires_at.utcoffset() is None:
            raise ValueError("会话过期时间必须带时区")
        session_id = secrets.token_urlsafe(32)
        session = AuthSession(access_token, secrets.token_urlsafe(32), expires_at.astimezone(UTC))
        if replace_session_id is not None:
            self.delete(replace_session_id)
        self._sessions[session_id] = session
        return session_id, session

    def get(self, session_id: str) -> AuthSession | None:
        session = self._sessions.get(session_id)
        if session is not None and datetime.now(UTC) >= session.expires_at:
            self.delete(session_id)
            return None
        return session

    def delete(self, session_id: str) -> None:
        self._sessions.pop(session_id, None)
