"""方向 A 的离线检索、故障注入及两种 Trace 出口。"""

import asyncio
import json
import logging
from dataclasses import replace
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage, ToolMessage
from pydantic import ValidationError
from qdrant_client import AsyncQdrantClient, models

from app.agent import graph
from app.agent.state import AgentRuntimeContext
from app.agent.trace import TraceCollector, sanitize_retrieval
from app.config import Settings
from app.main import create_app
from app.rag import (
    EMBEDDING_DIMENSIONS, AsyncDashScopeEmbeddingClient, AsyncDashScopeReranker, AsyncRulesRetriever,
    HybridRulesRetriever, LocalBM25Index, RerankError, RuleSearchUnavailableError, load_rule_chunks,
)
from app.rag import retrieval
from app.rag.bm25 import idf, tokenize
from app.tools.rule_tools import execute_rule_tool_with_trace
from evals.retrieval_eval import EXPERIMENTS, PRODUCTION_MODES, run_latency_benchmark, run_retrieval_cases
from evals.retrieval_schema import load_retrieval_cases
from scripts import run_retrieval_evals as cli
from test_agent_graph_and_stream import ORIGIN, ScriptedModel, answer, ask, login, new_conversation, stream
from test_reliability_and_trace import RoleAwareLocalHub


CHUNKS = load_rule_chunks()
QUERY = "候补转正条件"
VECTOR = [1.0] + [0.0] * (EMBEDDING_DIMENSIONS - 1)


def point(chunk, score):
    return SimpleNamespace(
        id=chunk.point_id, score=score,
        payload=dict(title=chunk.title, source=chunk.source, text=chunk.text, content_hash=chunk.content_hash),
    )


def ranking(size):
    return {"results": [{"index": i, "relevance_score": (i + 1) / (size + 1)} for i in reversed(range(size))],
            "usage": {"total_tokens": 55}}


class Offline:
    def __init__(self, tmp_path):
        self.cfg = Settings(
            _env_file=None, dashscope_base_url="https://offline.test/v1", dashscope_api_key="offline",
            rule_retrieval_mode="hybrid_rerank", agent_sqlite_path=tmp_path / "agent.sqlite3",
            localhub_base_url="http://localhub.test", allowed_origins=[ORIGIN],
        )
        self.points = [point(CHUNKS[0], .92), point(CHUNKS[1], .84), point(CHUNKS[2], .45)]
        self.db = SimpleNamespace(query_points=AsyncMock(return_value=SimpleNamespace(points=self.points)))
        self.embed_requests = []
        self.rerank_requests = []
        self.vector_response = httpx.Response(200, json={"data": [{"index": 0, "embedding": VECTOR}]})
        self.rank_response = None
        self.embedder = AsyncDashScopeEmbeddingClient(self.cfg, transport=httpx.MockTransport(self.embed))
        self.ranker = AsyncDashScopeReranker(self.cfg, transport=httpx.MockTransport(self.rerank))
        self.dense = AsyncRulesRetriever(self.cfg, qdrant_client=self.db, embedder=self.embedder)
        self.searcher = HybridRulesRetriever(self.cfg, dense=self.dense, reranker=self.ranker)

    async def embed(self, request):
        self.embed_requests.append(request)
        if isinstance(self.vector_response, BaseException):
            raise self.vector_response
        return self.vector_response

    async def rerank(self, request):
        self.rerank_requests.append(request)
        if isinstance(self.rank_response, BaseException):
            raise self.rank_response
        if self.rank_response is not None:
            return self.rank_response
        return httpx.Response(200, json=ranking(len(json.loads(request.content)["documents"])))

    def run(self, query=QUERY, **kwargs):
        return asyncio.run(self.searcher.search_with_trace(query, **kwargs))

    @property
    def counts(self):
        return len(self.embed_requests), self.db.query_points.await_count, len(self.rerank_requests)

    async def close(self):
        await self.searcher.aclose()
        await self.embedder.aclose()
        await self.ranker.aclose()


@pytest.fixture
def rig(tmp_path):
    offline = Offline(tmp_path)
    yield offline
    asyncio.run(offline.close())


def test_positive_idf_terms_and_corpus_only_admission():
    index = LocalBM25Index.from_chunks(CHUNKS)
    assert (len(CHUNKS), index.df["规则"], index.df["活动"]) == (17, 17, 8)
    assert 0 < idf(17, 17) < idf(17, 8) < idf(17, 1)
    assert index.recall("xyzunknown", 8) == []
    assert index.recall("候补 候补", 8) == index.recall("候补", 8)
    assert {"5分钟", "300秒", "409", "abc123"} <= set(tokenize("５ 分钟 300秒 409 ABC123"))
    boundaries = "不 不能 不会 无法 已 未 仍 尚未 之前 之后 截止 到期 原有 重新 自动 主动"
    assert set(boundaries.split()) <= set(tokenize(boundaries))
    assert not tokenize("请问怎么可以是否有没有一下的了吗呢啊吧")
    # 单次出现、单文档、长度等于均值，BM25 分数恰为该词 IDF。
    single = LocalBM25Index.from_chunks([replace(CHUNKS[0], title="only", text="only\n正文")])
    assert single.recall("only", 1)[0].score == pytest.approx(idf(1, 1))
    bait = "热门场次专属通道能开发票吗"
    match = index.recall(bait, 1)[0]
    assert match.has_residual_terms and match.residual_coverage == 0 and match.term_coverage > .25
    assert index.search(bait) == []
    assert not index.recall(QUERY, 1)[0].has_residual_terms
    assert index.search(QUERY)[0]["citationId"] == index.recall(QUERY, 1)[0].chunk.point_id
    unknown = index.recall("候补 甲乙丙丁戊", 1)[0]
    assert unknown.oov_ratio == unknown.term_coverage == .5
    assert index.search("候补 甲乙丙丁戊", min_score=0, min_coverage=.6) == []


@pytest.mark.parametrize(("response", "reason"), [
    (httpx.ReadTimeout("secret"), "EMBEDDING_TIMEOUT"),
    (httpx.Response(200, json={"data": [{"index": 0, "embedding": [1]}]}), "EMBEDDING_INVALID_RESPONSE"),
    (httpx.Response(401), "EMBEDDING_AUTH_ERROR"),
    (httpx.Response(429), "EMBEDDING_RATE_LIMITED"),
    (httpx.Response(500), "EMBEDDING_UPSTREAM_ERROR"),
])
def test_embedding_failure_skips_both_remote_stages(rig, response, reason):
    rig.vector_response = response
    outcome = rig.run()
    trace = outcome.telemetry
    assert rig.counts == (1, 0, 0)
    assert trace["actualPath"] == "bm25_degraded" and trace["fallbackReasons"] == [reason]
    assert trace["rerankStatus"] == "skipped" and trace["rerankMs"] is trace["qdrantMs"] is None
    assert outcome.hits == LocalBM25Index.from_chunks(CHUNKS).search(QUERY)
    assert rig.embed_requests[0].extensions["timeout"]["read"] == 2.5


@pytest.mark.parametrize("malformed", [False, True])
def test_qdrant_failure_reranks_local_documents_only(rig, malformed):
    if malformed:
        rig.points[0].payload = {"text": "不可信正文"}
    else:
        rig.db.query_points.side_effect = TimeoutError()
    outcome = rig.run()
    trace = outcome.telemetry
    reason = "QDRANT_INVALID_RESPONSE" if malformed else "QDRANT_TIMEOUT"
    assert trace["fallbackReasons"] == [reason] and trace["actualPath"] == "bm25_rerank_degraded"
    assert rig.counts == (1, 1, 1)
    assert trace["rerankStatus"] == "ok" and trace["rerankTotalTokens"] == 55
    documents = json.loads(rig.rerank_requests[0].content)["documents"]
    assert set(documents) <= {c.text for c in CHUNKS} and len(documents) == 8


def test_broken_knowledge_keeps_startup_and_business_tools_available(rig, tmp_path, monkeypatch):
    missing = tmp_path / "missing"
    searcher = HybridRulesRetriever(rig.cfg, knowledge_dir=missing, dense=rig.dense, reranker=rig.ranker)
    assert searcher.bm25_unavailable_reason == "BM25_INDEX_UNAVAILABLE"
    result = asyncio.run(searcher.search_with_trace(QUERY))
    assert result.telemetry["actualPath"] == "dense_rerank_degraded"
    assert result.telemetry["fallbackReasons"] == ["BM25_INDEX_UNAVAILABLE"]
    assert rig.counts == (1, 1, 1) and result.hits[0]["citationId"] == CHUNKS[1].point_id
    rig.rank_response = httpx.Response(503)
    assert asyncio.run(searcher.search_with_trace(QUERY)).telemetry["actualPath"] == "dense_fallback"
    assert asyncio.run(searcher.search_with_trace(QUERY, mode="hybrid")).telemetry["actualPath"] == "dense_degraded"
    assert rig.counts == (3, 3, 2)
    rig.cfg.rule_retrieval_mode = "bm25"
    original = LocalBM25Index.from_knowledge_dir
    monkeypatch.setattr(LocalBM25Index, "from_knowledge_dir", lambda *_: original(missing))
    model = ScriptedModel(ask(("list_categories", {}), ("search_rules", {"query": QUERY})), AIMessage(content="已查分类"))
    app = create_app(rig.cfg, transport=httpx.MockTransport(RoleAwareLocalHub()), chat_model=model)
    with TestClient(app, base_url=ORIGIN) as client:
        assert client.get("/health").json()["config"] == rig.cfg.safe_summary()
        assert app.state.rule_searcher.bm25_unavailable_reason == "BM25_INDEX_UNAVAILABLE"
        headers = login(client)
        assert answer(stream(client, new_conversation(client, headers), headers, "查分类")) == "已查分类"
    payloads = {m.name: json.loads(m.content) for m in model.inputs[-1] if isinstance(m, ToolMessage)}
    assert "data" in payloads["list_categories"]
    assert payloads["search_rules"]["error"]["code"] == "RULES_UNAVAILABLE"


@pytest.mark.parametrize("defect", ["stale", "missing", "unknown"])
@pytest.mark.parametrize("mode", ["hybrid", "hybrid_rerank"])
def test_whole_dense_batch_discarded_even_outside_rerank_window(rig, defect, mode):
    rig.cfg.rule_rerank_candidate_limit = 1
    last = rig.points[-1]
    if defect == "unknown":
        last.id = "unknown"
    elif defect == "missing":
        del last.payload["content_hash"]
    else:
        last.payload["content_hash"] = "stale"
    result = rig.run(mode=mode, dense_unthresholded=True)
    assert rig.counts == (1, 1, 0)
    assert result.telemetry["fallbackReasons"] == ["CORPUS_VERSION_MISMATCH"]
    assert result.telemetry["actualPath"] == "bm25_degraded"
    assert result.telemetry["rerankStatus"] == ("skipped" if mode == "hybrid_rerank" else "not_enabled")
    assert result.hits == rig.searcher._index.search(QUERY)


@pytest.mark.parametrize("defect", [
    "empty", "short", "duplicate", "bad-json", "not-list", "not-item",
    ("index", True), ("index", 0.0), ("index", -1), ("index", 2),
    ("relevance_score", True), ("relevance_score", "0.9"), ("relevance_score", -1),
    ("relevance_score", 1.1), ("relevance_score", float("inf")), ("relevance_score", float("nan")),
])
def test_bad_rerank_restores_original_dense_scores_without_repeat(rig, defect):
    rig.cfg.rule_rerank_candidate_limit = 2
    data = ranking(2)
    if defect == "empty":
        data["results"] = []
    elif defect == "short":
        data["results"].pop()
    elif defect == "duplicate":
        data["results"][0]["index"] = 0
    elif defect == "not-list":
        data["results"] = {}
    elif defect == "not-item":
        data["results"][0] = None
    elif isinstance(defect, tuple):
        data["results"][0][defect[0]] = defect[1]
    rig.rank_response = httpx.Response(200, content="{" if defect == "bad-json" else json.dumps(data))
    result = rig.run(dense_unthresholded=True)
    assert rig.counts == (1, 1, 1)
    assert rig.db.query_points.await_args.kwargs["score_threshold"] is None
    assert result.telemetry["actualPath"] == "dense_fallback"
    assert result.telemetry["rerankStatus"] == "failed"
    assert result.telemetry["fallbackReasons"] == ["RERANK_INVALID_RESPONSE"]
    assert [h["score"] for h in result.hits] == [.92, .84]
    assert [h["citationId"] for h in result.hits] == [c.point_id for c in CHUNKS[:2]]


@pytest.mark.parametrize(("status", "data", "reason"), [
    (400, {}, "RERANK_INPUT_ERROR"), (401, {}, "RERANK_AUTH_ERROR"), (403, {}, "RERANK_AUTH_ERROR"),
    (429, {}, "RERANK_RATE_LIMITED"), (503, {}, "RERANK_UPSTREAM_ERROR"),
    (200, {"error": "private"}, "RERANK_UPSTREAM_ERROR"), (200, {"code": "private"}, "RERANK_UPSTREAM_ERROR"),
])
def test_rerank_failure_codes_and_independent_baseline(rig, status, data, reason):
    rig.cfg.rule_rerank_candidate_limit = 1
    rig.rank_response = httpx.Response(status, json=data)
    result = rig.run()
    assert result.telemetry["rerankInputCount"] == 1 and result.telemetry["fallbackReasons"] == [reason]
    assert [h["score"] for h in result.hits] == [.92, .84] and rig.counts == (1, 1, 1)


def test_successful_rerank_empty_is_final_and_request_matches_protocol(rig):
    rig.cfg.rule_rerank_min_score = 1
    result = rig.run()
    assert result.hits == [] and rig.counts == (1, 1, 1)
    trace = result.telemetry
    assert (trace["outcome"], trace["rerankStatus"], trace["degraded"]) == ("no_evidence", "ok", False)
    assert trace["rerankTotalTokens"] == 55 and trace["rerankInputCount"] == 8
    request = rig.rerank_requests[0]
    assert request.method == "POST" and str(request.url) == str(rig.cfg.dashscope_rerank_url)
    assert request.headers["authorization"] == "Bearer offline"
    documents = json.loads(request.content)["documents"]
    assert json.loads(request.content) == {
        "query": QUERY, "model": "qwen3-rerank", "documents": documents, "top_n": 8, "return_documents": False,
    }
    assert len(set(documents)) == 8


def test_double_failure_uses_strong_lexical_admission(rig):
    rig.db.query_points.side_effect = TimeoutError()
    rig.rank_response = httpx.ReadTimeout("private")
    result = rig.run("热门场次专属通道能开发票吗")
    assert rig.counts == (1, 1, 1) and not result.hits
    assert result.telemetry["actualPath"] == "bm25_degraded"
    assert result.telemetry["fallbackReasons"] == ["QDRANT_TIMEOUT", "RERANK_TIMEOUT"]


def tool(searcher, query=QUERY):
    runtime = AgentRuntimeContext(None, "offline", "test", rule_searcher=searcher)
    return asyncio.run(execute_rule_tool_with_trace("search_rules", {"query": query}, runtime))


@pytest.mark.parametrize("mode", PRODUCTION_MODES)
def test_unavailable_never_masquerades_as_no_evidence(rig, tmp_path, mode):
    rig.cfg.rule_retrieval_mode = mode
    rig.db.query_points.side_effect = TimeoutError()
    broken = HybridRulesRetriever(rig.cfg, dense=rig.dense, knowledge_dir=tmp_path, reranker=rig.ranker)
    payload, trace = tool(broken)
    assert payload == {"error": {"code": "RULES_UNAVAILABLE", "message": "公开规则知识库当前暂不可用，请稍后重试。"}}
    assert trace["outcome"] == "unavailable" and trace["returnedCount"] == 0
    assert rig.counts == ((0, 0, 0) if mode == "bm25" else (1, 1, 0))


@pytest.mark.parametrize("mode", PRODUCTION_MODES)
def test_no_evidence_is_a_normal_result(rig, mode):
    rig.cfg.rule_retrieval_mode = mode
    rig.points.clear()
    payload, trace = tool(rig.searcher, "xyznonesuch")
    assert set(payload) == {"data"} and payload["data"]["matched"] is False
    assert trace["outcome"] == "no_evidence" and not trace["degraded"]
    assert rig.counts == ((0, 0, 0) if mode == "bm25" else (1, 1, 0))


@pytest.mark.parametrize("qdrant_failed", [True, False])
def test_budget_exhaustion_skips_reranking(rig, monkeypatch, qdrant_failed):
    clock = retrieval.perf_counter()
    monkeypatch.setattr(retrieval, "perf_counter", lambda: clock)

    async def spent(*_, **kwargs):
        nonlocal clock
        clock += 6.1
        if qdrant_failed:
            raise TimeoutError()
        return SimpleNamespace(points=rig.points)

    rig.db.query_points.side_effect = spent
    result = rig.run()
    trace = result.telemetry
    assert trace["actualPath"] == ("bm25_degraded" if qdrant_failed else "dense_fallback")
    assert "RETRIEVAL_BUDGET_EXHAUSTED" in trace["fallbackReasons"]
    assert trace["rerankStatus"] == "skipped" and trace["rerankMs"] is None and rig.counts == (1, 1, 0)
    with pytest.raises(RuleSearchUnavailableError) as exc:
        rig.run(budget_seconds=0)
    assert exc.value.telemetry["fallbackReasons"] == ["RETRIEVAL_BUDGET_EXHAUSTED"]
    assert rig.counts == (1, 1, 0)


def test_turn_budget_spans_tool_batches_and_resets_next_turn(rig, monkeypatch):
    clock = graph.perf_counter()
    monkeypatch.setattr(graph, "perf_counter", lambda: clock)
    budgets = []
    original = rig.searcher.search_with_trace

    async def measured(*args, **kwargs):
        nonlocal clock
        budgets.append(kwargs["budget_seconds"])
        result = await original(*args, **kwargs)
        clock += min(6, budgets[-1])
        return result

    monkeypatch.setattr(rig.searcher, "search_with_trace", measured)
    call = ("search_rules", {"query": QUERY})
    model = ScriptedModel(ask(call), ask(call, call), AIMessage(content="完成"), ask(call), AIMessage(content="完成"))
    app = create_app(rig.cfg, transport=httpx.MockTransport(RoleAwareLocalHub()), chat_model=model, rule_searcher=rig.searcher)
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "规则")
        trace = next(data for name, data in events if name == "trace")
        assert trace["tools"][-1]["retrieval"]["fallbackReasons"] == ["RETRIEVAL_BUDGET_EXHAUSTED"]
        assert answer(stream(client, path, headers, "再查一次")) == "完成"
    assert budgets == [10, 4, 0, 10]
    assert rig.counts == (3, 3, 3)


@pytest.mark.parametrize("stage", ["embedding", "qdrant", "rerank"])
def test_real_cancellation_stops_at_current_stage(rig, monkeypatch, stage):
    async def exercise():
        entered = asyncio.Event()

        async def blocked(*args, **kwargs):
            entered.set()
            await asyncio.Event().wait()

        if stage == "embedding":
            monkeypatch.setattr(rig.embedder, "embed_query", AsyncMock(side_effect=blocked))
        elif stage == "qdrant":
            rig.db.query_points.side_effect = blocked
        else:
            monkeypatch.setattr(rig.ranker, "rerank", AsyncMock(side_effect=blocked))
        task = asyncio.create_task(rig.searcher.search_with_trace(QUERY))
        await asyncio.wait_for(entered.wait(), 1)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        if stage == "embedding":
            assert rig.embedder.embed_query.await_count == 1 and rig.counts == (0, 0, 0)
        else:
            assert rig.counts == (1, 1, 0)
            if stage == "rerank":
                assert rig.ranker.rerank.await_count == 1

    asyncio.run(exercise())


def test_query_deadlines_and_borrowed_http_client(rig):
    async def exercise():
        calls = []

        async def delayed(request):
            calls.append(request)
            await asyncio.sleep(1)
            pytest.fail("未执行总超时")

        async with httpx.AsyncClient(transport=httpx.MockTransport(delayed)) as client:
            reranker = AsyncDashScopeReranker(rig.cfg, client=client)
            with pytest.raises(RerankError) as timeout:
                await reranker.rerank(QUERY, ["x"], timeout_seconds=.01)
            assert timeout.value.reason == "RERANK_TIMEOUT"
            await reranker.aclose()
            assert not client.is_closed
            no_key = AsyncDashScopeReranker(Settings(_env_file=None, dashscope_api_key=None), client=client)
            with pytest.raises(RerankError) as missing:
                await no_key.rerank(QUERY, ["x"], timeout_seconds=1)
            assert missing.value.reason == "RERANK_NOT_CONFIGURED"
            assert len(calls) == 1
            rig.cfg.rule_embedding_timeout_seconds = .01
            dense = AsyncRulesRetriever(
                rig.cfg, qdrant_client=rig.db, embedder=AsyncDashScopeEmbeddingClient(rig.cfg, client=client),
            )
            searcher = HybridRulesRetriever(rig.cfg, dense=dense, reranker=rig.ranker)
            outcome = await searcher.search_with_trace(QUERY)
            assert outcome.telemetry["fallbackReasons"] == ["EMBEDDING_TIMEOUT"]
            assert len(calls) == 2 and rig.counts == (0, 0, 0)

    asyncio.run(exercise())


def test_two_concurrent_sessions_do_not_share_trace_or_query(rig, monkeypatch):
    async def exercise():
        entered, resume = asyncio.Event(), asyncio.Event()
        real = rig.embedder.embed_query

        async def interleaved(query, timeout_seconds=None):
            if query == QUERY:
                entered.set()
                await resume.wait()
                raise TimeoutError()
            await entered.wait()
            resume.set()
            return await real(query, timeout_seconds)

        mock = AsyncMock(side_effect=interleaved)
        monkeypatch.setattr(rig.embedder, "embed_query", mock)
        contexts = [AgentRuntimeContext(None, "test", cid, rule_searcher=rig.searcher) for cid in ("a", "b")]
        first, second = await asyncio.gather(*(
            execute_rule_tool_with_trace("search_rules", {"query": query}, runtime)
            for query, runtime in zip((QUERY, "主动退出候补"), contexts, strict=True)
        ))
        assert mock.await_count == 2 and rig.counts == (1, 1, 1)
        assert first[1]["fallbackReasons"] == ["EMBEDDING_TIMEOUT"] and second[1]["fallbackReasons"] == []
        assert first[1]["actualPath"] == "bm25_degraded" and second[1]["actualPath"] == "hybrid_rerank"
        assert first[1]["rerankTotalTokens"] is None and second[1]["rerankTotalTokens"] == 55
        assert all(q not in repr((first[1], second[1])) for q in (QUERY, "主动退出候补"))
        assert not hasattr(rig.searcher, "last_telemetry")

    asyncio.run(exercise())


@pytest.mark.parametrize("role", ["USER", "ADMIN"])
def test_tool_message_log_sse_and_persisted_trace_have_distinct_boundaries(rig, role, caplog):
    query = "私密原始查询" + QUERY
    rig.db.query_points.side_effect = TimeoutError()
    model = ScriptedModel(
        ask(("search_rules", {"query": query}), ("search_rules", {"query": query}), ("list_categories", {})),
        AIMessage(content="查询完成", usage_metadata={"input_tokens": 8, "output_tokens": 2, "total_tokens": 10}),
    )
    app = create_app(rig.cfg, transport=httpx.MockTransport(RoleAwareLocalHub(system_role=role)),
                     chat_model=model, rule_searcher=rig.searcher)
    caplog.set_level(logging.INFO, logger="app.agent.graph")
    with TestClient(app, base_url=ORIGIN) as client:
        headers = login(client)
        path = new_conversation(client, headers)
        events = stream(client, path, headers, "查一下规则")
        detail = client.get(path).json()
    assert answer(events) == "查询完成" and rig.counts == (2, 2, 2)
    calls = [json.loads(m.content) for m in model.inputs[-1] if isinstance(m, ToolMessage) and m.name == "search_rules"]
    assert len(calls) == 2
    for payload in calls:
        assert set(payload) == {"data"} and set(payload["data"]) == {"matched", "hits"}
        assert set(payload["data"]["hits"][0]) == {"title", "source", "text", "score", "excerpt", "citationId"}
    citations = [data["items"] for name, data in events if name == "citations"]
    assert len(citations) == 2 and citations[0] == citations[1]
    assert len({c["citationId"] for c in citations[-1]}) == len(citations[-1]) == 4
    logs = [r for r in caplog.records if r.name == "app.agent.graph" and r.msg == "search_rules"]
    assert len(logs) == 2 and all(r.queryLength == len(query) for r in logs)
    assert query not in repr([vars(r) for r in logs]) + repr(events) + repr(detail) + repr(calls)
    traces = [data for name, data in events if name == "trace"]
    if role == "USER":
        assert not traces and "traces" not in detail
        assert "QDRANT_TIMEOUT" not in repr(events) + repr(detail)
        return
    assert detail["traces"] == traces and len(traces) == 1
    trace = traces[0]
    assert not trace["degraded"] and trace["errorCategory"] == "NONE" and trace["tokenUsage"]["totalTokens"] == 10
    assert trace["citationIds"] == [c["citationId"] for c in citations[-1]]
    assert "retrieval" not in trace["tools"][-1]
    for i in (0, 1):
        telemetry = trace["tools"][i]["retrieval"]
        assert logs[i].retrieval == telemetry and telemetry["degraded"]
        assert telemetry["rerankTotalTokens"] == 55 and telemetry["fallbackReasons"] == ["QDRANT_TIMEOUT"]


def test_trace_whitelist_drops_untrusted_fields_and_values(rig):
    trace = rig.run().telemetry
    unsafe = dict(trace, query="secret", fallbackReasons=["secret", "QDRANT_TIMEOUT"], rerankMs="secret")
    safe = sanitize_retrieval(unsafe)
    assert safe["fallbackReasons"] == ["QDRANT_TIMEOUT"] and "secret" not in repr(safe)
    assert sanitize_retrieval(dict(trace, actualPath="secret")) is None
    collector = TraceCollector("run", "conversation")
    collector.record_tool("list_categories", {}, 0, status="success", retrieval=trace)
    assert "retrieval" not in collector.tools[0]


def test_dense_explicit_none_strict_threshold_and_default_match_in_memory(rig):
    async def exercise():
        client = AsyncQdrantClient(":memory:")
        try:
            await client.create_collection(
                rig.cfg.qdrant_collection,
                vectors_config=models.VectorParams(size=EMBEDDING_DIMENSIONS, distance=models.Distance.COSINE),
            )
            await client.upsert(rig.cfg.qdrant_collection, points=[
                models.PointStruct(id=rig.points[0].id, payload=rig.points[0].payload, vector=VECTOR),
            ])
            dense = AsyncRulesRetriever(rig.cfg, qdrant_client=client, embedder=rig.embedder)
            rig.cfg.rule_retrieval_mode = "dense"
            hybrid = HybridRulesRetriever(rig.cfg, dense=dense)
            assert await dense.search(QUERY) == await hybrid.search(QUERY)
            assert await dense.search(QUERY, min_score=1) == []
            raw = await dense.recall_dense(QUERY, limit=8, min_score=None)
            assert raw.candidates[0].content_hash == CHUNKS[0].content_hash
            assert raw.candidates[0].rank == 1 and len(rig.embed_requests) == 4
        finally:
            await client.close()

    asyncio.run(exercise())


@pytest.mark.parametrize("url", ["https://user@host.test", "https://host.test?q=1", "https://host.test/#x"])
def test_new_settings_are_validated_without_expanding_health_check(url):
    with pytest.raises(ValidationError):
        Settings(_env_file=None, dashscope_rerank_url=url)
    config = Settings(_env_file=None)
    assert config.rule_retrieval_mode == "hybrid_rerank" and config.rule_rerank_min_score == 0.40
    assert set(config.safe_summary()) == {
        "localhub_base_url", "qdrant_url", "qdrant_collection", "llm_model", "embedding_model",
        "dashscope_api_key_configured",
    }


def test_modes_rrf_ranking_thresholds_and_candidate_diagnostics(rig):
    lexical = rig.searcher._index.recall(QUERY, 8)
    unique = next(c for c in CHUNKS if c.point_id not in {match.chunk.point_id for match in lexical})
    rig.points[0] = point(unique, .92)
    rig.points[1] = point(lexical[0].chunk, .84)
    hybrid = rig.run(mode="hybrid")
    assert hybrid.hits[0]["citationId"] == lexical[0].chunk.point_id
    assert hybrid.hits[0]["score"] == pytest.approx(
        1 / (rig.cfg.rule_rrf_k + 2) + 1 / (rig.cfg.rule_rrf_k + 1)
    )
    assert hybrid.telemetry["unionCount"] == 9
    assert hybrid.candidate_diagnostics.dense == [unique.source, lexical[0].chunk.source]
    assert hybrid.candidate_diagnostics.rrf[0] == lexical[0].chunk.source
    assert rig.counts == (1, 1, 0)
    outcome = rig.run()
    assert [h["score"] for h in outcome.hits] == pytest.approx([8 / 9, 7 / 9, 6 / 9, 5 / 9])
    assert outcome.telemetry["actualPath"] == "hybrid_rerank" and not outcome.telemetry["degraded"]
    assert rig.counts == (2, 2, 1)
    rig.db.query_points.side_effect = TimeoutError()
    assert rig.run(mode="hybrid").telemetry["actualPath"] == "bm25_degraded"
    assert rig.counts == (3, 3, 1)


def test_latency_benchmark_reverses_per_query_without_any_shared_calls(rig, monkeypatch):
    cases = load_retrieval_cases("dev")
    recorded = AsyncMock(wraps=rig.searcher.search_with_trace)
    monkeypatch.setattr(rig.searcher, "search_with_trace", recorded)
    summary = asyncio.run(run_latency_benchmark(cases, rig.searcher))
    assert len(cases) == 44 and rig.counts == (267, 267, 89)
    assert [(c.args[0], c.kwargs["mode"]) for c in recorded.await_args_list] == [
        (case.query, mode)
        for batch, modes in [(cases[:1], PRODUCTION_MODES), (cases, PRODUCTION_MODES), (cases, PRODUCTION_MODES[::-1])]
        for case in batch for mode in modes
    ]
    assert summary["warmup"]["count"] == 4 and summary["warmup"]["rerank_total_tokens"] == 55
    assert summary["rerank_total_tokens"] == 88 * 55
    assert summary["rerank_total_tokens_including_warmup"] == 89 * 55
    for run in summary["rounds"] + [summary["combined"]]:
        for mode, stats in run.items():
            assert stats["count"] == stats["normal"] == (88 if run == summary["combined"] else 44)
            assert 0 <= stats["p50_ms"] <= stats["p95_ms"] and stats["avg_ms"] > 0
            assert stats["degraded"] == stats["timeouts"] == stats["errors"] == 0
            assert stats["rerank_total_tokens"] == (stats["count"] * 55 if mode == "hybrid_rerank" else 0)


def test_latency_counts_timeouts_and_failures_separately(rig):
    rig.vector_response = httpx.ReadTimeout("test")
    summary = asyncio.run(run_latency_benchmark(load_retrieval_cases("dev")[:1], rig.searcher))
    combined = summary["combined"]
    assert combined["dense"]["timeouts"] == combined["dense"]["errors"] == 2
    assert combined["hybrid_rerank"]["timeouts"] == combined["hybrid_rerank"]["degraded"] == 2
    assert combined["bm25"]["normal"] == 2 and rig.counts == (9, 0, 0)


def test_all_experiments_use_the_correct_limits_and_thresholds(rig):
    case = load_retrieval_cases("dev")[0]
    for mode in EXPERIMENTS:
        result = asyncio.run(run_retrieval_cases([case], rig.searcher, mode=mode))[0]
        assert not result.error and result.telemetry and result.diagnostics
        assert not result.degraded
    assert rig.counts == (5, 5, 3)
    calls = [call.kwargs for call in rig.db.query_points.await_args_list]
    assert [c["score_threshold"] for c in calls] == [.45, None, .45, .45, .45]
    assert [c["limit"] for c in calls] == [4, 8, 8, 8, 8]
    inputs = [json.loads(r.content)["documents"] for r in rig.rerank_requests]
    assert inputs[0] == [c.text for c in CHUNKS[:2]]
    assert inputs[2] == [c.text for c in CHUNKS]


def test_cli_dev_ablation_reuses_one_vector_per_case_and_records_overrides(rig, tmp_path, monkeypatch):
    cases = load_retrieval_cases("dev")[:2]
    original = cli.SharedQueryEmbedder
    monkeypatch.setattr(cli, "load_retrieval_cases", lambda split: cases)
    monkeypatch.setattr(cli, "Settings", lambda **kw: Settings(
        _env_file=None, dashscope_base_url="https://offline.test/v1", dashscope_api_key="offline", **kw,
    ))
    monkeypatch.setattr(cli, "SharedQueryEmbedder", lambda cfg: original(cfg, transport=httpx.MockTransport(rig.embed)))
    monkeypatch.setattr(cli, "AsyncRulesRetriever", lambda cfg, **kw: AsyncRulesRetriever(cfg, qdrant_client=rig.db, **kw))
    monkeypatch.setattr(cli, "HybridRulesRetriever", lambda cfg, **kw: HybridRulesRetriever(cfg, reranker=rig.ranker, **kw))
    assert cli.main([
        "--ablation-dev", "--skip-consistency-check", "--dense-unthresholded", "--rrf-k", "39",
        "--rerank-min-score", ".5", "--bm25-min-score", "1.2", "--bm25-min-coverage", ".3",
        "--out-dir", str(tmp_path), "--tag", "offline",
    ]) == 0
    data = json.loads((tmp_path / "retrieval-dev-ablation-offline.json").read_bytes())
    assert (tmp_path / "retrieval-dev-ablation-offline.md").is_file()
    config = data["manifest"]["config"]
    assert config["dense_unthresholded"] and config["shared_embedding"]
    assert config["rrf_k"] == 39 and config["rerank_min_score"] == .5
    assert config["bm25_min_score"] == 1.2 and config["bm25_min_coverage"] == .3
    assert list(data["metrics"]) == list(EXPERIMENTS) and len(data["paired_vs_e0"]) == 6
    assert rig.counts == (2, 10, 6)
    assert [c.kwargs["score_threshold"] for c in rig.db.query_points.await_args_list] == [.45, None, .45, .45, None] * 2


@pytest.mark.parametrize("flags", [
    ["--ablation-dev"], ["--latency-benchmark"], ["--mode", "e5"], ["--rrf-k", "80"],
    ["--mode", "hybrid", "--compare-baseline", "bm25"],
    ["--mode", "hybrid", "--compare-baseline", "dense", "--rerank-min-score", ".3"],
    ["--mode", "hybrid", "--compare-baseline", "dense", "--skip-consistency-check"],
])
def test_blind_cli_rejects_unfrozen_runs_before_loading_data(flags):
    with pytest.raises(SystemExit):
        cli.parse_args(["--split", "heldout", *flags])


def test_gate_cli_with_synthetic_cases_never_reads_the_blind_files(rig, tmp_path, monkeypatch, capsys):
    example = load_retrieval_cases("dev")[0]
    cases = [example.model_copy(update={
        "split": "heldout", "case_id": f"ret-heldout-{i:03}", "query": f"private-test-only-{i}",
        "category": "exact_term" if i <= 38 else "hard_oos" if i <= 53 else "easy_oos",
        "answerability": "full" if i <= 38 else "none", "required_source_groups": [[CHUNKS[0].source]] if i <= 38 else [],
    }) for i in range(1, 69)]
    monkeypatch.setattr(cli, "load_retrieval_cases", lambda _: cases)
    monkeypatch.setattr(cli, "DATASET_FILES", {"heldout": SimpleNamespace(read_bytes=lambda: b"synthetic")})
    monkeypatch.setattr(cli, "Settings", lambda: rig.cfg)
    monkeypatch.setattr(cli, "create_qdrant_client", lambda _: SimpleNamespace(close=lambda: None))
    monkeypatch.setattr(cli, "verify_qdrant_corpus_consistency", lambda *args: None)
    monkeypatch.setattr(cli, "HybridRulesRetriever", lambda *a, **kw: rig.searcher)
    assert cli.main([
        "--split", "heldout", "--mode", "hybrid_rerank", "--compare-baseline", "dense",
        "--out-dir", str(tmp_path), "--tag", "synthetic",
    ]) == 0
    name = "retrieval-heldout-hybrid_rerank-vs-dense-synthetic"
    raw = (tmp_path / f"{name}.json").read_text(encoding="utf-8")
    md = (tmp_path / f"{name}.md").read_text(encoding="utf-8")
    report = json.loads(raw)
    assert report["baseline_metrics"]["count"] == report["metrics"]["count"] == 68
    assert "gate_a" in report and "ci_95" in report["paired"] and "p_value" in report["paired"]
    output = raw + md + capsys.readouterr().out
    for forbidden in ("private-test-only", "ret-heldout-", "case_id", "details", "query", CHUNKS[0].source):
        assert forbidden not in output
    assert rig.counts == (136, 136, 68)


def test_modes_and_single_candidate_can_be_selected_before_loading_dataset():
    for mode in (*PRODUCTION_MODES, *EXPERIMENTS):
        assert cli.parse_args(["--split", "dev", "--mode", mode]).mode == mode
    args = cli.parse_args(["--split", "heldout", "--compare-baseline", "hybrid_rerank"])
    assert (args.mode, args.compare_baseline) == ("hybrid_rerank", "dense")


def test_missing_hash_without_local_snapshot_is_unavailable(rig, tmp_path):
    del rig.points[0].payload["content_hash"]
    broken = HybridRulesRetriever(rig.cfg, dense=rig.dense, knowledge_dir=tmp_path, reranker=rig.ranker)
    payload, trace = tool(broken)
    assert payload["error"]["code"] == "RULES_UNAVAILABLE" and trace["outcome"] == "unavailable"
    assert trace["fallbackReasons"] == ["BM25_INDEX_UNAVAILABLE", "CORPUS_VERSION_MISMATCH"]
    assert rig.counts == (1, 1, 0)


def test_qdrant_timeout_limits_whole_stage_and_respects_bm25_rerank_limit(rig):
    async def pending(*args, **kwargs):
        await asyncio.Event().wait()

    rig.db.query_points.side_effect = pending
    rig.cfg.rule_qdrant_timeout_seconds = .01
    rig.cfg.rule_recall_limit = 1
    rig.cfg.rule_rerank_candidate_limit = 3
    outcome = rig.run()
    assert outcome.telemetry["fallbackReasons"] == ["QDRANT_TIMEOUT"]
    assert outcome.telemetry["rerankInputCount"] == 3 and rig.counts == (1, 1, 1)


def test_rerank_deadline_yields_dense_fallback_once(rig, monkeypatch):
    async def pending(*args, **kwargs):
        await asyncio.Event().wait()

    rig.cfg.rule_rerank_timeout_seconds = .01
    mock = AsyncMock(side_effect=pending)
    monkeypatch.setattr(rig.ranker, "rerank", mock)
    outcome = rig.run()
    assert outcome.telemetry["fallbackReasons"] == ["RERANK_TIMEOUT"]
    assert outcome.telemetry["actualPath"] == "dense_fallback"
    assert mock.await_count == 1 and rig.counts[:2] == (1, 1)


def test_async_document_ingest_keeps_original_timeout(rig):
    async def exercise():
        assert await rig.embedder.embed_query(QUERY, timeout_seconds=.5) == VECTOR
        assert await rig.embedder.embed_documents([QUERY]) == [VECTOR]

    asyncio.run(exercise())
    assert [req.extensions["timeout"]["read"] for req in rig.embed_requests] == [.5, rig.cfg.llm_timeout_seconds]


def test_invalid_configuration_rejects_nan_out_of_range_and_unknown_mode():
    for key, value in {
        "rule_retrieval_mode": "e4", "rule_recall_limit": 0, "rule_rerank_candidate_limit": 21,
        "rule_rrf_k": 201, "rule_bm25_min_score": float("nan"), "rule_bm25_min_coverage": 1.01,
        "rule_rerank_min_score": -1, "rule_retrieval_timeout_seconds": 0, "rule_embedding_timeout_seconds": 0,
        "rule_qdrant_timeout_seconds": -1, "rule_rerank_timeout_seconds": float("inf"), "rule_turn_budget_seconds": 0,
    }.items():
        with pytest.raises(ValidationError):
            Settings(_env_file=None, **{key: value})
