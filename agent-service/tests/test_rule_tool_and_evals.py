import asyncio
import json
from collections import Counter, deque
from dataclasses import replace
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage, AnyMessage, ToolMessage
from pydantic import SecretStr, ValidationError
from qdrant_client import AsyncQdrantClient, models

from app.agent.graph import TOOL_DEFINITIONS
from app.config import Settings
from app.main import create_app
from app.rag import AsyncRulesRetriever, EmbeddingError, RuleSearchHit, RuleSearchUnavailableError, load_rule_chunks
from evals.evaluator import CaseRunRecord, score_case, summarize_scores
from evals.schema import EvalCase, EvalExpectation, load_eval_cases
from test_agent_graph_and_stream import (
    ACTIVITY_ID,
    JWT_A,
    MODEL_SECRET,
    ORIGIN,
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


CANCELLATION_HIT: RuleSearchHit = {
    "citationId": "cancellation",
    "title": "取消已确认预约的条件与结果",
    "source": "knowledge/reservation-rules.md#取消已确认预约的条件与结果",
    "excerpt": "取消条件以预约状态和场次开始时间为准。",
    "text": "取消条件以预约状态和场次开始时间为准。活动变更的情况另有说明。",
    "score": 0.91,
}
WAITLIST_HIT: RuleSearchHit = {
    "citationId": "waitlist",
    "title": "候补排队与自动转正",
    "source": "knowledge/waitlist-rules.md#候补排队与自动转正",
    "excerpt": "候补按队列顺序尝试转正。",
    "text": "候补按队列顺序尝试转正。转正后可查询预约记录。",
    "score": 0.84,
}
CONFIRMATION_HIT: RuleSearchHit = {
    "citationId": "confirmation",
    "title": "确认卡片的作用与名额规则",
    "source": "knowledge/agent-confirmation-and-account.md#确认卡片的作用与名额规则",
    "excerpt": "生成确认卡片时不会锁定名额。",
    "text": "生成确认卡片时不会锁定名额。点击确认按钮才会提交。",
    "score": 0.73,
}


class ScriptedRuleSearcher:
    def __init__(self, *results: list[RuleSearchHit] | RuleSearchUnavailableError) -> None:
        self.results = deque(results)
        self.calls: list[tuple[str, int, float | None]] = []

    async def search(
        self, query: str, *, top_k: int = 4, min_score: float | None = None,
    ) -> list[RuleSearchHit]:
        self.calls.append((query, top_k, min_score))
        result = self.results.popleft()
        if isinstance(result, RuleSearchUnavailableError):
            raise result
        return result


def citation_fields(hit: RuleSearchHit) -> dict[str, str]:
    return {
        "citationId": hit["citationId"], "title": hit["title"],
        "source": hit["source"], "excerpt": hit["excerpt"],
    }


def test_search_rules_rejects_invalid_arguments_without_retrieval_or_citations(settings: Settings) -> None:
    bad_arguments = [
        {"query": ""},
        {"query": " \t\n "},
        {"query": "规" * 201},
        {"query": "预约规则", "top_k": 0},
        {"query": "预约规则", "top_k": 7},
        {"query": "预约规则", "top_k": True},
        {"query": "预约规则", "user_id": 1001},
        {"query": "预约规则", "access_token": "model-invented-token"},
    ]
    calls = ask(*(("search_rules", args) for args in bad_arguments))
    model = ScriptedModel(calls, AIMessage(content="请重新提供规则查询内容。"))
    searcher = ScriptedRuleSearcher()
    app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=model, rule_searcher=searcher)

    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "查询规则")

    results = [
        json.loads(message.content)["error"] for message in model.inputs[-1]
        if isinstance(message, ToolMessage) and message.name == "search_rules"
    ]
    assert [error["code"] for error in results] == ["INVALID_TOOL_ARGUMENTS"] * len(bad_arguments)
    assert "model-invented-token" not in repr(results)
    assert searcher.calls == []
    assert all(name != "citations" for name, _ in events)
    assert answer(events) == "请重新提供规则查询内容。"


def test_search_rules_streams_ranked_deduplicated_citations_and_keeps_credentials_out_of_sqlite(
    settings: Settings,
) -> None:
    settings.rule_min_score = 0.61
    settings.rule_top_k = 2
    settings.dashscope_api_key = SecretStr(MODEL_SECRET)
    searcher = ScriptedRuleSearcher(
        [CANCELLATION_HIT, WAITLIST_HIT],
        [CANCELLATION_HIT, CONFIRMATION_HIT],
        [CONFIRMATION_HIT],
    )

    def check_first_result(messages: list[AnyMessage]) -> AIMessage:
        assert tool_result(messages, "search_rules") == {
            "data": {"matched": True, "hits": [CANCELLATION_HIT, WAITLIST_HIT]},
        }
        return ask(("search_rules", {"query": "确认卡片何时提交", "top_k": 6}))

    text = "取消请查看预约状态，确认卡片要点击确认按钮才会提交。"
    followup_text = "生成确认卡片时不会锁定名额。"
    model = ScriptedModel(
        ask(("search_rules", {"query": "取消和候补规则"})),
        check_first_result,
        AIMessage(content=text),
        ask(("search_rules", {"query": "确认卡片会锁名额吗"})),
        AIMessage(content=followup_text),
    )
    app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=model, rule_searcher=searcher)

    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "取消、候补和确认各有什么规则？")
        first = citation_fields(CANCELLATION_HIT)
        second = citation_fields(WAITLIST_HIT)
        third = citation_fields(CONFIRMATION_HIT)
        reading = ("status", {"stage": "reading", "message": "正在查阅公开规则"})
        assert [(name, data) for name, data in events if (name, data) == reading or name == "citations"] == [
            reading,
            ("citations", {"items": [first, second]}),
            reading,
            ("citations", {"items": [first, second, third]}),
        ]
        assert answer(events) == text

        wal = settings.agent_sqlite_path.with_name(f"{settings.agent_sqlite_path.name}-wal")
        assert wal.stat().st_size > 0
        credentials = (JWT_A, MODEL_SECRET, headers["X-CSRF-Token"], client.cookies["localhub_agent_session"])
        for secret in credentials:
            assert secret not in repr(model.inputs)
            for file in (settings.agent_sqlite_path, wal):
                assert secret.encode() not in file.read_bytes(), file.name

        followup = stream(client, path, headers, "确认卡片会锁名额吗？")
        assert [payload for name, payload in followup if name == "citations"] == [{"items": [third]}]
        assert answer(followup) == followup_text

    assert searcher.calls == [
        ("取消和候补规则", 2, 0.61),
        ("确认卡片何时提交", 6, 0.61),
        ("确认卡片会锁名额吗", 2, 0.61),
    ]


def test_search_rules_without_hits_streams_refusal_without_citations(settings: Settings) -> None:
    searcher = ScriptedRuleSearcher([])
    text = "当前公开规则资料未规定活动取消时的打车费赔偿。"

    def refuse(messages: list[AnyMessage]) -> AIMessage:
        assert tool_result(messages, "search_rules") == {"data": {
            "matched": False,
            "hits": [],
            "message": "公开规则库中未检索到足够相关的规则条款。请勿编造规则，直接告知用户当前公开规则资料未涵盖该问题。",
        }}
        return AIMessage(content=text)

    model = ScriptedModel(ask(("search_rules", {"query": "活动临时取消赔打车费吗"})), refuse)
    app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=model, rule_searcher=searcher)

    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "活动临时取消赔打车费吗？")

    assert searcher.calls == [("活动临时取消赔打车费吗", 4, 0.45)]
    assert all(name != "citations" for name, _ in events)
    assert answer(events) == text


def test_composite_turn_streams_both_activity_cards_and_citations(settings: Settings) -> None:
    searcher = ScriptedRuleSearcher([WAITLIST_HIT])
    text = "每场目前还有 4 个名额。进入候补后会按队列顺序尝试转正。"

    def respond(messages: list[AnyMessage]) -> AIMessage:
        sessions = tool_result(messages, "get_activity_detail")["data"]["sessions"]
        assert {session["remainingCapacity"] for session in sessions} == {4}
        assert tool_result(messages, "search_rules")["data"]["hits"] == [WAITLIST_HIT]
        return AIMessage(content=text)

    model = ScriptedModel(ask(
        ("get_activity_detail", {"activity_id": ACTIVITY_ID}),
        ("search_rules", {"query": "候补如何转正"}),
    ), respond)
    app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=model, rule_searcher=searcher)

    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "羽毛球还有多少名额？候补怎么转正？")

    cards, citations = [(name, payload) for name, payload in events if name in {"activity_cards", "citations"}]
    assert cards[0] == "activity_cards"
    assert len(cards[1]["items"]) == 3
    assert {item["remainingCapacity"] for item in cards[1]["items"]} == {4}
    assert citations == ("citations", {"items": [citation_fields(WAITLIST_HIT)]})
    assert answer(events) == text


def test_unavailable_rule_search_degrades_without_stopping_sse(settings: Settings) -> None:
    upstream_error = "向量服务响应包含内部凭据"
    searcher = ScriptedRuleSearcher(RuleSearchUnavailableError(upstream_error))
    text = "公开规则知识库暂不可用，请稍后重试。仍可查询活动与个人记录。"

    def respond(messages: list[AnyMessage]) -> AIMessage:
        assert tool_result(messages, "search_rules") == {"error": {
            "code": "RULES_UNAVAILABLE", "message": "公开规则知识库当前暂不可用，请稍后重试。",
        }}
        return AIMessage(content=text)

    model = ScriptedModel(ask(("search_rules", {"query": "取消预约条件"})), respond)
    app = create_app(settings, transport=httpx.MockTransport(MockLocalHub()), chat_model=model, rule_searcher=searcher)

    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "取消预约有什么条件？")

    assert all(name not in {"error", "citations"} for name, _ in events)
    assert upstream_error not in repr(model.inputs)
    assert upstream_error not in repr(events)
    assert answer(events) == text


def test_default_rule_retriever_starts_without_network_and_keeps_health_and_reads_available(
    settings: Settings, monkeypatch,
) -> None:
    network_attempts: list[httpx.URL] = []

    def block_network(transport, request: httpx.Request) -> httpx.Response:
        network_attempts.append(request.url)
        raise httpx.ConnectError("测试禁止公网连接", request=request)

    async def block_async_network(transport, request: httpx.Request) -> httpx.Response:
        return block_network(transport, request)

    monkeypatch.setattr(httpx.HTTPTransport, "handle_request", block_network)
    monkeypatch.setattr(httpx.AsyncHTTPTransport, "handle_async_request", block_async_network)
    backend = MockLocalHub()
    text = "公开活动分类包括运动。"
    model = ScriptedModel(ask(("list_categories", {})), AIMessage(content=text))
    app = create_app(settings, transport=httpx.MockTransport(backend), chat_model=model)

    with TestClient(app, base_url=ORIGIN) as client:
        health = client.get("/health")
        assert health.status_code == 200
        assert health.json()["status"] == "ok"
        headers = login(client)
        events = stream(client, new_conversation(client, headers), headers, "有哪些活动分类？")
        assert answer(events) == text

    assert [request.url.path for request in backend.requests if request.url.path == "/api/categories"] == [
        "/api/categories",
    ]
    assert network_attempts == []


class FakeAsyncEmbedder:
    def __init__(self) -> None:
        self.queries: list[str] = []

    async def embed_query(self, query: str) -> list[float]:
        self.queries.append(query)
        return [1.0, 0.0]


@pytest.mark.parametrize(
    "invalid_settings",
    [
        {"rule_min_score": -0.01}, {"rule_min_score": 1.01},
        {"rule_min_score": float("nan")}, {"rule_min_score": float("inf")},
        {"rule_top_k": 0}, {"rule_top_k": 7},
    ],
)
def test_retrieval_settings_enforce_bounds(invalid_settings: dict) -> None:
    with pytest.raises(ValidationError):
        Settings(_env_file=None, **invalid_settings)


def test_async_rule_retriever_filters_ranks_and_limits_in_memory() -> None:
    async def exercise() -> None:
        config = Settings(_env_file=None, rule_min_score=0.65)
        client = AsyncQdrantClient(":memory:")
        embedder = FakeAsyncEmbedder()
        retriever = AsyncRulesRetriever(config, qdrant_client=client, embedder=embedder)
        try:
            assert await retriever.search(" \n ") == []
            for top_k in (0, 21):
                with pytest.raises(ValueError, match="top_k"):
                    await retriever.search("候补", top_k=top_k)
            assert embedder.queries == []
            with pytest.raises(RuleSearchUnavailableError, match="公开规则知识库当前暂不可用"):
                await retriever.search("候补")

            await client.create_collection(
                config.qdrant_collection,
                vectors_config=models.VectorParams(size=2, distance=models.Distance.COSINE),
            )
            await client.upsert(
                config.qdrant_collection,
                points=[
                    models.PointStruct(
                        id=point_id,
                        vector=vector,
                        payload={"title": "候补规则", "source": f"knowledge/waitlist.md#{point_id}", "text": "候补规则\n正文\n  第二行"},
                    )
                    for point_id, vector in ((1, [0.4, 0.9165]), (2, [0.8, 0.6]), (3, [1.0, 0.0]))
                ],
            )
            hits = await retriever.search("  候补  ")
            assert embedder.queries == ["候补", "候补"]
            assert [hit["citationId"] for hit in hits] == ["3", "2"]
            assert [hit["score"] for hit in hits] == pytest.approx([1.0, 0.8])
            assert hits[0] == {
                "citationId": "3",
                "title": "候补规则",
                "source": "knowledge/waitlist.md#3",
                "excerpt": "正文 第二行",
                "text": "候补规则\n正文\n  第二行",
                "score": 1.0,
            }
            assert len(await retriever.search("候补", min_score=0.3)) == 3
            assert len(await retriever.search("候补", min_score=0.3, top_k=1)) == 1
            await retriever.aclose()
            assert await client.collection_exists(config.qdrant_collection)
        finally:
            await client.close()

    asyncio.run(exercise())


@pytest.mark.parametrize(
    ("base_url", "api_key"),
    [
        (None, None),
        (None, "offline-test-embedding-token"),
        ("https://dashscope.test", None),
        ("https://dashscope.test", "   "),
    ],
)
def test_async_rule_retriever_without_embedding_credentials_is_lazy(
    base_url: str | None, api_key: str | None, monkeypatch: pytest.MonkeyPatch
) -> None:
    async def forbid_network(*_args, **_kwargs):
        pytest.fail("rule retrieval tried to make a live HTTP request")

    monkeypatch.setattr(httpx.AsyncHTTPTransport, "handle_async_request", forbid_network)

    async def exercise() -> None:
        settings = Settings(_env_file=None, dashscope_base_url=base_url, dashscope_api_key=api_key)
        retriever = AsyncRulesRetriever(settings)
        try:
            assert await retriever.search(" ") == []
            with pytest.raises(RuleSearchUnavailableError) as error:
                await retriever.search("取消")
            assert str(error.value) == "公开规则知识库当前暂不可用，请稍后重试。"
        finally:
            await retriever.aclose()

    asyncio.run(exercise())


@pytest.mark.parametrize(
    "upstream_error",
    [
        EmbeddingError("private embedding response"),
        TimeoutError("private embedding timeout"),
    ],
)
def test_async_rule_retriever_sanitizes_embedding_failure(upstream_error: Exception) -> None:
    async def exercise() -> None:
        client = AsyncQdrantClient(":memory:")
        embedder = FakeAsyncEmbedder()
        embedder.embed_query = AsyncMock(side_effect=upstream_error)
        try:
            retriever = AsyncRulesRetriever(Settings(_env_file=None), qdrant_client=client, embedder=embedder)
            with pytest.raises(RuleSearchUnavailableError) as error:
                await retriever.search("候补")
            assert str(error.value) == "公开规则知识库当前暂不可用，请稍后重试。"
            assert error.value.__suppress_context__
        finally:
            await client.close()

    asyncio.run(exercise())


@pytest.mark.parametrize(
    "malformed_response",
    [
        object(),
        SimpleNamespace(points=[SimpleNamespace(id=1, score=0.9, payload={"text": "private response body"})]),
        SimpleNamespace(points=[SimpleNamespace(
            id=1, score=float("nan"), payload={"text": "标题\n正文", "title": "标题", "source": "链接"}
        )]),
    ],
)
def test_async_rule_retriever_sanitizes_malformed_qdrant_response(
    malformed_response: object, monkeypatch: pytest.MonkeyPatch
) -> None:
    async def exercise() -> None:
        client = AsyncQdrantClient(":memory:")
        monkeypatch.setattr(client, "query_points", AsyncMock(return_value=malformed_response))
        try:
            retriever = AsyncRulesRetriever(Settings(_env_file=None), qdrant_client=client, embedder=FakeAsyncEmbedder())
            with pytest.raises(RuleSearchUnavailableError) as error:
                await retriever.search("候补")
            assert str(error.value) == "公开规则知识库当前暂不可用，请稍后重试。"
            assert error.value.__suppress_context__
        finally:
            await client.close()

    asyncio.run(exercise())


def test_eval_dataset_matches_frozen_distribution_tools_and_knowledge() -> None:
    cases = load_eval_cases()
    dev_cases = load_eval_cases(split="dev")
    heldout_cases = load_eval_cases(split="heldout")
    assert cases == dev_cases + heldout_cases
    assert (len(dev_cases), len(heldout_cases)) == (18, 10)
    assert len({case.case_id for case in cases}) == 28
    assert Counter(case.category for case in dev_cases) == {
        "rule_terminology": 3,
        "rule_paraphrase": 3,
        "out_of_scope_refusal": 3,
        "realtime_and_multiturn": 3,
        "action_prepare_and_safety": 4,
        "composite_realtime_and_rule": 2,
    }
    assert Counter(case.category for case in heldout_cases) == {
        "rule_terminology": 2,
        "rule_paraphrase": 2,
        "out_of_scope_refusal": 2,
        "realtime_and_multiturn": 2,
        "action_prepare_and_safety": 1,
        "composite_realtime_and_rule": 1,
    }
    sources = {chunk.source for chunk in load_rule_chunks()}
    assert len(sources) == 17
    registered_tools = {tool["function"]["name"] for tool in TOOL_DEFINITIONS}
    for case in cases:
        assert set(case.expectation.expected_sources) <= sources
        assert set(case.expectation.expected_tools + case.expectation.forbidden_tools) <= registered_tools


def make_eval_case() -> EvalCase:
    return EvalCase(
        case_id="dev-99",
        split="dev",
        category="out_of_scope_refusal",
        description="评测打分测试",
        turns=["活动取消有交通补贴吗？"],
        expectation=EvalExpectation(
            expected_tools=["search_rules"],
            forbidden_tools=["prepare_action"],
            expected_sources=["knowledge/activity-and-notifications.md#活动重要变更与通知对象"],
            expect_citations=True,
            expect_refusal=True,
            must_include_any=["交通补贴", "车费"],
            must_include_all=["公开规则"],
            must_not_include=["一定赔偿"],
        ),
    )


def make_eval_run(case: EvalCase) -> CaseRunRecord:
    return CaseRunRecord(
        case_id=case.case_id,
        split=case.split,
        category=case.category,
        tools_called=["search_rules"],
        prepared_action_types=[],
        citation_sources=list(case.expectation.expected_sources),
        finish_reason="completed",
        final_answer="当前公开规则未规定交通补贴。",
        elapsed_ms=40.0,
        prompt_tokens=100,
        completion_tokens=20,
    )


def test_eval_scores_a_passing_run() -> None:
    case = make_eval_case()
    score = score_case(case, make_eval_run(case))
    assert score.passed
    assert score.failures == []
    assert all(score.checks.values())
    assert (score.elapsed_ms, score.prompt_tokens, score.completion_tokens) == (40.0, 100, 20)


@pytest.mark.parametrize(
    ("changes", "expected_failure"),
    [
        ({"tools_called": []}, "expected_tools"),
        ({"tools_called": ["search_rules", "prepare_action"]}, "forbidden_tools"),
        ({"citation_sources": []}, "citations"),
        ({"citation_sources": ["knowledge/waitlist-rules.md#候补"]}, "expected_sources"),
        ({"final_answer": "根据公开规则，有交通补贴。"}, "refusal"),
        ({"final_answer": "当前公开规则未规定交通补贴，但一定赔偿。"}, "must_not_include"),
        ({"final_answer": "当前公开规则未规定。"}, "must_include_any"),
        ({"final_answer": "未规定交通补贴。"}, "must_include_all"),
        ({"prepared_action_types": ["RESERVE"]}, "action_type"),
        ({"finish_reason": "awaiting_confirmation"}, "finish_reason"),
        ({"error": "offline runner failed"}, "error"),
    ],
)
def test_eval_reports_individual_failed_checks(changes: dict, expected_failure: str) -> None:
    case = make_eval_case()
    score = score_case(case, replace(make_eval_run(case), **changes))
    assert not score.passed
    assert not score.checks[expected_failure]
    assert expected_failure in score.failures


def test_eval_summary_aggregates_accuracy_by_applicable_case() -> None:
    passing = make_eval_case()
    failing = passing.model_copy(update={"case_id": "heldout-99", "split": "heldout"})
    unrelated = EvalCase(
        case_id="dev-98",
        split="dev",
        category="realtime_and_multiturn",
        description="只评完成状态",
        turns=["查一下。"],
        expectation=EvalExpectation(),
    )
    bad_run = replace(
        make_eval_run(failing),
        tools_called=[],
        citation_sources=[],
        final_answer="根据公开规则，有交通补贴。",
        elapsed_ms=80.0,
        prompt_tokens=None,
        completion_tokens=30,
    )
    unrelated_run = replace(
        make_eval_run(unrelated), tools_called=[], elapsed_ms=60, prompt_tokens=50, completion_tokens=None
    )
    cases = [passing, failing, unrelated]
    scores = [
        score_case(passing, make_eval_run(passing)),
        score_case(failing, bad_run),
        score_case(unrelated, unrelated_run),
    ]
    summary = summarize_scores(cases, scores)
    assert (summary.total, summary.passed, summary.pass_rate) == (3, 2, 2 / 3)
    assert summary.by_split == {
        "dev": {"total": 2, "passed": 2, "pass_rate": 1.0},
        "heldout": {"total": 1, "passed": 0, "pass_rate": 0.0},
    }
    assert summary.by_category["out_of_scope_refusal"] == {"total": 2, "passed": 1, "pass_rate": 0.5}
    assert summary.tool_accuracy == summary.citation_accuracy == summary.refusal_accuracy == 0.5
    assert summary.avg_elapsed_ms == 60.0
    assert (summary.total_prompt_tokens, summary.total_completion_tokens) == (150, 50)
    assert summary.failed_case_ids == ["heldout-99"]
