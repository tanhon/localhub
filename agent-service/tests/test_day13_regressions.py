import asyncio
import json
from collections import deque

import httpx
import pytest
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage, AnyMessage, HumanMessage

from app.config import Settings
from app.main import create_app
from tests.test_agent_graph_and_stream import (
    ACTION_END,
    ACTION_EXPIRES_AT,
    ACTION_ID,
    ACTION_SESSION_ID,
    ACTION_START,
    ACTIVITY_ID,
    CONVERSATIONS,
    EMAIL_A,
    EMAIL_B,
    JWT_A,
    ORDER_ID,
    ORIGIN,
    MockActionLocalHub,
    MockLocalHub,
    ScriptedModel,
    answer,
    api_response,
    ask,
    async_user_conversation,
    login,
    new_conversation,
    parse_sse,
    settings,
    stream,
)


class StatefulHotActionLocalHub(MockActionLocalHub):
    """Simulates hot-action lifecycle across confirm (202/200), GET recovery, and terminal replay."""

    def __init__(self, confirm_steps: list[tuple[int, dict]], get_steps: list[tuple[int, dict]]) -> None:
        super().__init__()
        self.confirm_steps = deque(confirm_steps)
        self.get_steps = deque(get_steps)
        self.reject_calls = 0
        self.rejected = False

    def _snapshot(
        self,
        *,
        status: str,
        action_type: str = "RESERVE",
        confirmed_at: str | None = None,
        result: dict | None = None,
    ) -> dict:
        return {
            "actionId": ACTION_ID,
            "actionType": action_type,
            "sessionId": ACTION_SESSION_ID,
            "targetId": None,
            "status": status,
            "expiresAt": ACTION_EXPIRES_AT,
            "createdAt": "2026-12-05T09:00:00Z",
            "confirmedAt": confirmed_at,
            "card": {
                "activityId": ACTIVITY_ID,
                "activityTitle": "羽毛球",
                "venueName": "社区体育馆",
                "startsAt": ACTION_START,
                "endsAt": ACTION_END,
                "remainingCapacitySnapshot": 1,
                "summary": "准备预约，该场次较热门、名额可能较少，确认后结果可能需要稍等片刻。",
            },
            "result": result,
            "error": None,
        }

    def __call__(self, request: httpx.Request) -> httpx.Response:
        path = request.url.path
        if path == f"/api/agent-actions/{ACTION_ID}/confirm":
            self.action_requests.append(request)
            assert request.method == "POST" and request.headers["authorization"] == f"Bearer {JWT_A}"
            if self.rejected:
                return httpx.Response(409, json={"code": 409, "message": "当前操作状态不允许确认"})
            http_status, overrides = self.confirm_steps.popleft()
            return httpx.Response(
                http_status,
                json={"code": 200, "message": "success", "data": self._snapshot(**overrides)},
            )
        if path == f"/api/agent-actions/{ACTION_ID}/reject":
            self.action_requests.append(request)
            assert request.method == "POST" and request.headers["authorization"] == f"Bearer {JWT_A}"
            self.reject_calls += 1
            self.rejected = True
            return api_response(self._snapshot(status="REJECTED"))
        if path == f"/api/agent-actions/{ACTION_ID}" and request.method == "GET" and self.get_steps:
            self.action_requests.append(request)
            assert request.headers["authorization"] == f"Bearer {JWT_A}"
            http_status, overrides = self.get_steps.popleft()
            return httpx.Response(
                http_status,
                json={"code": 200, "message": "success", "data": self._snapshot(**overrides)},
            )
        return super().__call__(request)


def test_restart_recovery_hot_action_unknown_retry_and_terminal_replay(settings: Settings) -> None:
    confirmed_at = "2026-12-05T09:01:00Z"
    succeeded = {
        "status": "SUCCEEDED",
        "confirmed_at": confirmed_at,
        "result": {"reservationOrderId": ORDER_ID, "waitlistEntryId": None},
    }
    backend = StatefulHotActionLocalHub(
        confirm_steps=[
            (202, {"status": "EXECUTING", "confirmed_at": confirmed_at}),
            (202, {"status": "EXECUTING", "confirmed_at": confirmed_at}),
            (200, succeeded),
        ],
        get_steps=[
            (200, {"status": "UNKNOWN", "confirmed_at": confirmed_at}),
            (200, succeeded),
        ],
    )
    model = ScriptedModel(
        ask(("prepare_action", {"action_type": "RESERVE", "session_id": ACTION_SESSION_ID})),
        AIMessage(content="已准备好预约确认卡，请核对后点击确认。"),
    )

    # 1. 重启前准备确认卡并首次确认返回 202 EXECUTING
    app1 = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)
    with TestClient(app1, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "帮我预约羽毛球")
        assert answer(events, "awaiting_confirmation") == "已准备好预约确认卡，请核对后点击确认。"
        msg_id = events[0][1]["messageId"]
        action_id = [p["actionId"] for name, p in events if name == "confirmation_card"][0]
        assert action_id == ACTION_ID

        first_confirm = client.post(f"/api/v1/actions/{action_id}/confirm", headers=headers)
        assert first_confirm.status_code == 202
        assert first_confirm.headers["cache-control"] == "no-store"
        assert first_confirm.json()["status"] == "EXECUTING"

    # 2. 模拟服务重启并重新登录：找回 actionRefs -> GET 发现 UNKNOWN -> 二次 confirm 续传 -> GET 终态 -> 终态重放
    app2 = create_app(settings, transport=httpx.MockTransport(backend))
    with TestClient(app2, base_url=ORIGIN) as client:
        headers = login(client)
        detail = client.get(path).json()
        assert len(detail["actionRefs"]) == 1
        assert detail["actionRefs"][0]["actionId"] == action_id
        assert detail["actionRefs"][0]["messageId"] == msg_id
        assert detail["actionRefs"][0]["createdAt"]

        probe_unknown = client.get(f"/api/v1/actions/{action_id}")
        assert probe_unknown.status_code == 200
        assert probe_unknown.json()["status"] == "UNKNOWN"

        retry_confirm = client.post(f"/api/v1/actions/{action_id}/confirm", headers=headers)
        assert retry_confirm.status_code == 202
        assert retry_confirm.json()["status"] == "EXECUTING"

        settled = client.get(f"/api/v1/actions/{action_id}")
        assert settled.status_code == 200
        assert settled.json()["status"] == "SUCCEEDED"
        assert settled.json()["result"]["reservationOrderId"] == str(ORDER_ID)

        replay_confirm = client.post(f"/api/v1/actions/{action_id}/confirm", headers=headers)
        assert replay_confirm.status_code == 200
        assert replay_confirm.json()["status"] == "SUCCEEDED"
        assert replay_confirm.json()["result"]["reservationOrderId"] == str(ORDER_ID)


def test_conversation_lock_isolates_sessions_and_releases_after_409_and_delete_guard(
    settings: Settings,
) -> None:
    async def exercise() -> None:
        started_a, release_a = asyncio.Event(), asyncio.Event()

        async def route_model(messages: list[AnyMessage]) -> AIMessage:
            last_text = next(m.content for m in reversed(messages) if isinstance(m, HumanMessage))
            if last_text == "会话A第一轮":
                started_a.set()
                await release_a.wait()
                return AIMessage(content="会话A第一轮完成。")
            return AIMessage(content=f"收到：{last_text}")

        model = ScriptedModel(route_model, route_model, route_model)
        app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=model)
        async with app.router.lifespan_context(app), httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url=ORIGIN
        ) as client:
            headers, path_a = await async_user_conversation(client)
            created_b = await client.post(CONVERSATIONS, headers=headers)
            assert created_b.status_code == 201
            path_b = f"{CONVERSATIONS}/{created_b.json()['conversationId']}"

            task_a = asyncio.create_task(
                client.post(f"{path_a}/messages/stream", headers=headers, json={"content": "会话A第一轮"})
            )
            try:
                await asyncio.wait_for(started_a.wait(), timeout=5)
                # 同会话并发发送与并发删除均返回 409
                dup_a = await client.post(
                    f"{path_a}/messages/stream", headers=headers, json={"content": "并发插入"}
                )
                assert dup_a.status_code == 409
                del_a = await client.delete(path_a, headers=headers)
                assert del_a.status_code == 409

                # 同用户的另一会话 B 不受会话 A 的锁阻塞
                resp_b = await asyncio.wait_for(
                    client.post(f"{path_b}/messages/stream", headers=headers, json={"content": "会话B并行"}),
                    timeout=5,
                )
                assert resp_b.status_code == 200
                assert answer(parse_sse(resp_b)) == "收到：会话B并行"
            finally:
                release_a.set()
                resp_a = await asyncio.wait_for(task_a, timeout=5)

            assert answer(parse_sse(resp_a)) == "会话A第一轮完成。"
            # 锁释放后，会话 A 可继续对话并可在空闲时软删除
            next_a = await client.post(
                f"{path_a}/messages/stream", headers=headers, json={"content": "会话A第二轮"}
            )
            assert answer(parse_sse(next_a)) == "收到：会话A第二轮"
            assert (await client.delete(path_a, headers=headers)).status_code == 204
            assert (await client.get(path_a)).status_code == 404

    asyncio.run(exercise())


def test_restart_preserves_multi_turn_checkpoint_reject_replay_and_cross_user_isolation(
    settings: Settings,
) -> None:
    backend = StatefulHotActionLocalHub(confirm_steps=[], get_steps=[])
    model1 = ScriptedModel(
        ask(("prepare_action", {"action_type": "RESERVE", "session_id": ACTION_SESSION_ID})),
        AIMessage(content="确认卡已生成。"),
    )
    app1 = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model1)
    with TestClient(app1, base_url=ORIGIN) as client:
        headers_a = login(client, EMAIL_A)
        path = new_conversation(client, headers_a)
        events = stream(client, path, headers_a, "我想约羽毛球")
        assert answer(events, "awaiting_confirmation") == "确认卡已生成。"

        # 拒绝终态幂等重放，且已拒绝后不可再确认
        r1 = client.post(f"/api/v1/actions/{ACTION_ID}/reject", headers=headers_a)
        r2 = client.post(f"/api/v1/actions/{ACTION_ID}/reject", headers=headers_a)
        assert r1.status_code == 200 and r1.json()["status"] == "REJECTED"
        assert r2.status_code == 200 and r2.json()["status"] == "REJECTED"
        assert client.post(f"/api/v1/actions/{ACTION_ID}/confirm", headers=headers_a).status_code == 409

    # 重启后跨用户隔离 + 原用户继续多轮对话承接 checkpoint 记忆
    model2 = ScriptedModel(AIMessage(content="好的，刚才那场羽毛球已放弃，我们看其他场次。"))
    app2 = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model2)
    with TestClient(app2, base_url=ORIGIN) as client_b:
        headers_b = login(client_b, EMAIL_B)
        assert client_b.get(path).status_code == 404
        assert client_b.post(f"{path}/messages/stream", headers=headers_b, json={"content": "偷看"}).status_code == 404
        assert client_b.delete(path, headers=headers_b).status_code == 404

    with TestClient(app2, base_url=ORIGIN) as client_a:
        headers_a = login(client_a, EMAIL_A)
        detail = client_a.get(path).json()
        assert [m["content"] for m in detail["messages"]] == ["我想约羽毛球", "确认卡已生成。"]
        assert len(detail["actionRefs"]) == 1

        turn2 = stream(client_a, path, headers_a, "那帮我换个别的吧")
        assert answer(turn2) == "好的，刚才那场羽毛球已放弃，我们看其他场次。"
        human_history = [m.content for m in model2.inputs[0] if isinstance(m, HumanMessage)]
        assert len(human_history) == 2
        assert human_history[0] == "我想约羽毛球"
        assert "[系统实时状态同步" in human_history[1]
        assert human_history[1].endswith("用户本轮消息：那帮我换个别的吧")
        # 持久化消息列表保持纯净用户原话，不写入瞬态同步锚点
        detail_after = client_a.get(path).json()
        assert [m["content"] for m in detail_after["messages"] if m["role"] == "user"] == [
            "我想约羽毛球",
            "那帮我换个别的吧",
        ]
