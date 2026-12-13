import json

import httpx
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage, AnyMessage, ToolMessage

from app.config import Settings
from app.main import create_app
from tests.test_agent_graph_and_stream import (
    ACTION_ID,
    ACTION_SESSION_ID,
    ACTIVITY_ID,
    ORIGIN,
    MockActionLocalHub,
    MockLocalHub,
    ScriptedModel,
    answer,
    ask,
    login,
    new_conversation,
    settings,
    stream,
    tool_result,
)
from tests.test_rule_tool_and_evals import ScriptedRuleSearcher, citation_fields


SMOKE_RULE_HIT = {
    "citationId": "day15-smoke:0",
    "title": "烟测体验课签到规则 - 条款 DAY15-SMOKE-9941",
    "source": "day15-smoke.md",
    "excerpt": "条款 DAY15-SMOKE-9941：参加者需提前 37 分钟到达蓝鲸签到台完成核验。",
    "score": 0.91,
}


def test_ungrounded_rule_claim_triggers_forced_search_rules_and_cites_real_rule(settings: Settings) -> None:
    searcher = ScriptedRuleSearcher([SMOKE_RULE_HIT])
    grounded_text = "根据公开规则条款 DAY15-SMOKE-9941，需提前 37 分钟到达蓝鲸签到台。"

    def answer_after_forced_search(messages: list[AnyMessage]) -> AIMessage:
        result = tool_result(messages, "search_rules")
        assert result["data"]["matched"] is True
        assert result["data"]["hits"] == [SMOKE_RULE_HIT]
        return AIMessage(content=grounded_text)

    model = ScriptedModel(
        AIMessage(content="我已查询 LocalHub 平台当前公开规则，但现有公开规则中未规定或未涵盖条款编号 DAY15-SMOKE-9941。"),
        answer_after_forced_search,
    )
    app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=model, rule_searcher=searcher)

    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(
            client,
            new_conversation(client, headers),
            headers,
            "请查 LocalHub 烟测体验课站内规则，条款 DAY15-SMOKE-9941 要求提前几分钟到哪个签到台？",
        )

    assert len(searcher.calls) == 1
    assert "DAY15-SMOKE-9941" in searcher.calls[0][0]
    assert [payload for name, payload in events if name == "citations"] == [
        {"items": [citation_fields(SMOKE_RULE_HIT)]}
    ]
    assert answer(events) == grounded_text


def test_explicit_rule_query_forced_search_is_bounded_when_unmatched(settings: Settings) -> None:
    searcher = ScriptedRuleSearcher([])
    final_refusal = "我已查询平台当前公开规则，但现有公开规则中未规定或未涵盖该条款。"

    def answer_after_miss(messages: list[AnyMessage]) -> AIMessage:
        assert tool_result(messages, "search_rules")["data"]["matched"] is False
        return AIMessage(content=final_refusal)

    model = ScriptedModel(
        AIMessage(content="一般没有这个规则。"),
        answer_after_miss,
    )
    app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=model, rule_searcher=searcher)

    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "请查站内规则条款 TEST-9999 的要求。")

    assert len(searcher.calls) == 1
    assert all(name != "citations" for name, _ in events)
    assert answer(events) == final_refusal


def test_out_of_scope_query_does_not_trigger_forced_rule_search(settings: Settings) -> None:
    searcher = ScriptedRuleSearcher([SMOKE_RULE_HIT])
    oos_text = "办理出国护照和购买高铁票不属于 LocalHub 平台的服务范围。"
    model = ScriptedModel(AIMessage(content=oos_text))
    app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=model, rule_searcher=searcher)

    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "请问怎么在你们平台办理出国护照和买高铁票？")

    assert searcher.calls == []
    assert answer(events) == oos_text


def test_prepare_action_formats_shanghai_time_and_valid_minutes_for_model(settings: Settings) -> None:
    utc_created = "2026-12-13T12:54:49Z"
    utc_expires = "2026-12-13T12:59:49Z"
    utc_start = "2026-12-17T12:54:47Z"
    utc_end = "2026-12-17T14:54:47Z"

    class UtcActionBackend(MockActionLocalHub):
        def __call__(self, request: httpx.Request) -> httpx.Response:
            response = super().__call__(request)
            if request.method == "POST" and response.status_code in (200, 201):
                body = json.loads(response.content)
                if isinstance(body.get("data"), dict) and "card" in body["data"]:
                    body["data"]["createdAt"] = utc_created
                    body["data"]["expiresAt"] = utc_expires
                    body["data"]["card"]["startsAt"] = utc_start
                    body["data"]["card"]["endsAt"] = utc_end
                    return httpx.Response(response.status_code, json=body)
            return response

    captured_payload: dict = {}

    def verify_and_reply(messages: list[AnyMessage]) -> AIMessage:
        payload = next(
            json.loads(m.content)
            for m in reversed(messages)
            if isinstance(m, ToolMessage) and m.name == "prepare_action"
        )
        captured_payload.update(payload)
        return AIMessage(content="已为您准备预约确认卡片，场次时间 2026-12-17 20:54-22:54，确认卡片 5 分钟内有效。")

    model = ScriptedModel(
        ask(("prepare_action", {"action_type": "RESERVE", "session_id": ACTION_SESSION_ID})),
        verify_and_reply,
    )
    app = create_app(settings, transport=httpx.MockTransport(UtcActionBackend()), chat_model=model)

    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "帮我预约这场羽毛球")

    # SSE 确认卡片保持后端权威 ISO 时间戳不变
    card_event = next(payload for name, payload in events if name == "confirmation_card")
    assert card_event["actionId"] == ACTION_ID
    assert card_event["startsAt"] == utc_start
    assert card_event["endsAt"] == utc_end
    assert card_event["expiresAt"] == utc_expires

    # 传给模型的 ToolMessage 已转换为北京时间并携带权威 5 分钟有效期提示
    data = captured_payload["data"]
    assert data["createdAt"] == "2026-12-13T20:54:49+08:00"
    assert data["expiresAt"] == "2026-12-13T20:59:49+08:00"
    assert data["card"]["startsAt"] == "2026-12-17T20:54:47+08:00"
    assert data["card"]["endsAt"] == "2026-12-17T22:54:47+08:00"
    assert data["validDurationMinutes"] == 5
    assert "2026-12-17 20:54 - 22:54" in data["displayTimeNotice"]
    assert "5 分钟" in data["displayTimeNotice"]
    assert "2026-12-13 20:59" in data["displayTimeNotice"]
    assert answer(events, "awaiting_confirmation").endswith("5 分钟内有效。")
