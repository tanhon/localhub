import json
import sqlite3
from pathlib import Path
from typing import Any

import httpx
import pytest
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage, AnyMessage
from openai import RateLimitError
from pydantic import SecretStr

from app.config import Settings
from app.main import create_app
from tests.test_agent_graph_and_stream import (
    ACTION_ID,
    ACTION_SESSION_ID,
    ACTIVITY_ID,
    CONVERSATIONS,
    JWT_A,
    MockActionLocalHub,
    MockLocalHub,
    ORIGIN,
    PREPARE_ARGS,
    ScriptedModel,
    answer,
    ask,
    login,
    new_conversation,
    stream,
)

USER_A = 1001


class RoleAwareLocalHub(MockActionLocalHub):
    def __init__(self, *, system_role: str = "ADMIN") -> None:
        super().__init__()
        self.system_role = system_role

    def __call__(self, request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/auth/me":
            return httpx.Response(
                200,
                json={
                    "code": 200,
                    "message": "ok",
                    "data": {
                        "id": USER_A,
                        "email": "admin@example.com" if self.system_role == "ADMIN" else "alice@example.com",
                        "displayName": "管理员" if self.system_role == "ADMIN" else "测试用户",
                        "avatarUrl": None,
                        "systemRole": self.system_role,
                    },
                },
            )
        return super().__call__(request)


@pytest.fixture
def fast_settings(tmp_path: Path) -> Settings:
    return Settings(
        _env_file=None,
        localhub_base_url="http://localhub.test",
        allowed_origins=[ORIGIN],
        agent_sqlite_path=tmp_path / "day10.sqlite3",
        dashscope_base_url="https://dashscope.test/v1",
        dashscope_api_key=SecretStr("test-key"),
        llm_timeout_seconds=5.0,
        llm_max_retries=3,
        llm_retry_base_delay_seconds=0.0,
        llm_retry_total_budget_seconds=10.0,
    )


def test_per_tool_self_correction_recovery_and_cancel_hint(fast_settings: Settings) -> None:
    backend = RoleAwareLocalHub(system_role="ADMIN")
    model = ScriptedModel(
        # 第 1 轮：search_activities 日期写反，且 prepare_action 取消缺少 target_id
        ask(
            ("search_activities", {"begin_date": "2026-12-20", "end_date": "2026-12-15", "keyword": "秘密关键词"}),
            ("prepare_action", {"action_type": "CANCEL_RESERVATION", "session_id": ACTION_SESSION_ID}),
        ),
        # 第 2 轮：两个工具各自用掉自己的 1 次自纠错机会后恢复成功
        ask(
            ("search_activities", {"begin_date": "2026-12-15", "end_date": "2026-12-20", "keyword": "秘密关键词"}),
        ),
        AIMessage(
            content="已为您找到 12 月 15 日至 20 日的社区活动。",
            usage_metadata={"input_tokens": 120, "output_tokens": 35, "total_tokens": 155},
        ),
    )
    app = create_app(fast_settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "查一下活动")
        assert answer(events) == "已为您找到 12 月 15 日至 20 日的社区活动。"

        # 验证取消操作缺 target_id 返回的是取消提示，而非日期范围错误
        tool_msgs = [m for m in model.inputs[1] if getattr(m, "name", None) == "prepare_action"]
        assert "目标记录" in tool_msgs[0].content
        assert "结束日期" not in tool_msgs[0].content

        # ADMIN 在 done 前收到 event: trace，且不含明文 keyword
        trace_events = [payload for name, payload in events if name == "trace"]
        assert len(trace_events) == 1
        trace = trace_events[0]
        assert events[-2][0] == "trace" and events[-1][0] == "done"
        assert trace["requestId"] == events[0][1]["runId"]
        assert trace["errorCategory"] == "NONE"
        assert trace["degraded"] is False
        assert trace["selfCorrections"] == 1
        assert trace["tokenUsage"] == {
            "inputTokens": 120, "outputTokens": 35, "totalTokens": 155, "source": "provider"
        }
        assert "秘密关键词" not in json.dumps(trace, ensure_ascii=False)
        retry_tools = [t for t in trace["tools"] if t["name"] == "search_activities"]
        assert len(retry_tools) == 2
        assert retry_tools[0]["status"] == "error" and retry_tools[0]["isRetry"] is False
        assert retry_tools[1]["status"] == "success" and retry_tools[1]["isRetry"] is True


def test_same_tool_second_arg_error_exhausts_and_summarizes(fast_settings: Settings) -> None:
    backend = RoleAwareLocalHub(system_role="ADMIN")
    model = ScriptedModel(
        # 同一回复中两次调用同一工具均失败，仅计 1 次纠错机会
        ask(
            ("search_activities", {"begin_date": "2026-12-20", "end_date": "2026-12-15"}),
            ("search_activities", {"page_num": 0}),
        ),
        # 第 2 轮同一工具依然参数错 -> 耗尽纠错次数
        ask(("search_activities", {"begin_date": "2026-12-25", "end_date": "2026-12-10"})),
        # 第 3 次调模型用纯文本向用户说明，不再继续调用工具
        AIMessage(content="您的结束日期早于开始日期，请核对日期范围后告诉我。"),
    )
    app = create_app(fast_settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "帮我查活动")
        assert answer(events) == "您的结束日期早于开始日期，请核对日期范围后告诉我。"
        trace = [payload for name, payload in events if name == "trace"][0]
        assert trace["errorCategory"] == "ARG_ERROR"
        assert trace["errorCode"] == "INVALID_TOOL_ARGUMENTS"
        assert len(model.inputs) == 3


def test_transient_rate_limit_recovers_within_same_turn(fast_settings: Settings) -> None:
    backend = RoleAwareLocalHub(system_role="ADMIN")

    def rate_limit(_messages: list[AnyMessage]) -> AIMessage:
        resp = httpx.Response(429, request=httpx.Request("POST", "https://dashscope.test/v1"))
        raise RateLimitError("rate limited", response=resp, body=None)

    model = ScriptedModel(rate_limit, rate_limit, AIMessage(content="限流重试后恢复成功。"))
    app = create_app(fast_settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "你好")
        assert answer(events) == "限流重试后恢复成功。"
        trace = [payload for name, payload in events if name == "trace"][0]
        assert trace["modelAttempts"] == 3
        assert trace["modelRetries"] == 2
        assert trace["degraded"] is False
        assert trace["errorCategory"] == "NONE"


def test_round2_timeout_degrades_gracefully_with_confirmation_card_and_valid_checkpoint(
    fast_settings: Settings,
) -> None:
    backend = RoleAwareLocalHub(system_role="ADMIN")

    def timeout_once(_messages: list[AnyMessage]) -> AIMessage:
        raise TimeoutError("round-2 timeout")

    model = ScriptedModel(
        ask(("prepare_action", PREPARE_ARGS)),
        timeout_once,
        AIMessage(content="后续追问依然正常。"),
    )
    app = create_app(fast_settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "帮我预约这个场次")
        # 有确认卡片时不发 event: error，而是降级收口并正常 awaiting_confirmation
        assert all(name != "error" for name, _ in events)
        text = answer(events, "awaiting_confirmation")
        assert "确认卡片" in text
        cards = [payload for name, payload in events if name == "confirmation_card"]
        assert len(cards) == 1 and cards[0]["actionId"] == ACTION_ID

        trace = [payload for name, payload in events if name == "trace"][0]
        assert trace["status"] == "awaiting_confirmation"
        assert trace["degraded"] is True
        assert trace["errorCategory"] == "MODEL_ERROR"
        assert trace["errorCode"] == "MODEL_TIMEOUT"

        # 确认降级追加的是新 AIMessage、未破坏 ToolMessage 配对，下一轮仍可继续对话
        next_events = stream(client, path, headers, "还有其他场次吗？")
        assert answer(next_events) == "后续追问依然正常。"


def test_round2_rate_limit_exhaustion_degrades_with_activity_cards(fast_settings: Settings) -> None:
    backend = RoleAwareLocalHub(system_role="ADMIN")

    def rate_limit(_messages: list[AnyMessage]) -> AIMessage:
        resp = httpx.Response(429, request=httpx.Request("POST", "https://dashscope.test/v1"))
        raise RateLimitError("rate limited", response=resp, body=None)

    model = ScriptedModel(
        ask(("get_activity_detail", {"activity_id": ACTIVITY_ID})),
        rate_limit,
        rate_limit,
        rate_limit,
        rate_limit,
    )
    app = create_app(fast_settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "看看活动 100 详情")
        assert all(name != "error" for name, _ in events)
        text = answer(events, "completed")
        assert "活动场次卡片" in text
        trace = [payload for name, payload in events if name == "trace"][0]
        assert trace["degraded"] is True
        assert trace["errorCategory"] == "MODEL_ERROR"
        assert trace["errorCode"] == "MODEL_RATE_LIMITED"
        assert trace["modelRetries"] == 3


def test_trace_strictly_hidden_from_user_and_persisted_for_admin_across_restart(
    fast_settings: Settings,
) -> None:
    # 1. 普通 USER 角色：SSE 无 trace 帧，GET 详情不含 traces 键，但服务端仍留痕
    user_backend = RoleAwareLocalHub(system_role="USER")
    user_model = ScriptedModel(
        ask(("invented_tool", {"secret": JWT_A})),
        AIMessage(content="您好，请问想查询什么活动？"),
    )
    user_app = create_app(fast_settings, transport=httpx.MockTransport(user_backend), chat_model=user_model)
    with TestClient(user_app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "测试普通用户视角")
        assert answer(events) == "您好，请问想查询什么活动？"
        assert all(name != "trace" for name, _ in events)
        detail = client.get(path).json()
        assert "traces" not in detail

        # 校验数据库里的 trace 已记录但完全脱敏，不含未知工具名或 JWT
        with sqlite3.connect(fast_settings.agent_sqlite_path) as conn:
            rows = conn.execute("SELECT trace_json FROM conversation_traces").fetchall()
        assert len(rows) == 1
        stored = rows[0][0]
        assert "__unknown_tool__" in stored
        assert "invented_tool" not in stored
        assert JWT_A not in stored

    # 2. ADMIN 角色：重启后 GET 详情能完整读取持久化 traces
    admin_backend = RoleAwareLocalHub(system_role="ADMIN")
    admin_app = create_app(fast_settings, transport=httpx.MockTransport(admin_backend))
    with TestClient(admin_app, base_url=ORIGIN) as client:
        login(client)
        admin_detail = client.get(path).json()
        assert "traces" in admin_detail and len(admin_detail["traces"]) == 1
        assert admin_detail["traces"][0]["tools"][0]["name"] == "__unknown_tool__"


def test_delete_checks_ownership_before_active_409_and_422_no_echo(fast_settings: Settings) -> None:
    backend = RoleAwareLocalHub(system_role="USER")
    app = create_app(fast_settings, transport=httpx.MockTransport(backend), chat_model=ScriptedModel())
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        conv_id = path.rsplit("/", 1)[-1]

        # 非本人会话即使正在 active 中也必须返回 404，不能泄漏 409
        other_id = "00000000-0000-4000-8000-000000000999"
        app.state.active_conversations.add(other_id)
        try:
            resp = client.delete(f"{CONVERSATIONS}/{other_id}", headers=headers)
            assert resp.status_code == 404
        finally:
            app.state.active_conversations.discard(other_id)

        # 非法消息体 422 不回显提交值，且带 Cache-Control: no-store
        secret_payload = "TOP_SECRET_INPUT_VALUE"
        bad = client.post(
            f"{CONVERSATIONS}/{conv_id}/messages/stream",
            headers=headers,
            content=json.dumps({"content": "", "leaked": secret_payload}),
        )
        assert bad.status_code == 422
        assert secret_payload not in bad.text
        assert bad.headers.get("cache-control") == "no-store"
