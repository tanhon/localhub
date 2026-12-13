import asyncio
import json
import sys
from dataclasses import asdict
from hashlib import sha256
from pathlib import Path
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch
from uuid import NAMESPACE_URL, uuid4, uuid5

import aiosqlite
import httpx
import pytest
from fastapi.testclient import TestClient
from langchain_core.messages import AIMessage, HumanMessage
from qdrant_client import AsyncQdrantClient, models

from app.agent.state import AgentRuntimeContext
from app.agent.trace import TraceCollector, sanitize_retrieval
from app.clients.rule_snapshot import RuleSnapshotClient
from app.config import Settings
from app.main import create_app
from app.rag.bm25 import LocalBM25Index
from app.rag.chunking import (
    DEFAULT_KNOWLEDGE_DIR, chunk_markdown, compute_snapshot_sha256, content_sha256,
    current_index_profile, load_rule_chunks, normalize_markdown,
)
from app.rag.embeddings import AsyncDashScopeEmbeddingClient, EmbeddingError
from app.rag.reranker import RerankResult
from app.rag.retrieval import HybridRulesRetriever
from app.rag.rules_store import AsyncRulesRetriever, CollectionConfigError, RuleSearchUnavailableError
from app.rag.snapshot import ManagedRuleSnapshotStore, RuleRequestError
from app.rag.sync import GCRequest, RuleSyncCoordinator, SyncRequest
from app.storage.conversations import ConversationStore
from app.tools.rule_tools import execute_rule_tool_with_trace
from scripts import ingest_rules


PROFILE = "text-embedding-v4:1024:chunk-v1"
TOKEN = "offline-internal-token"
HEADERS = {"X-Internal-Token": TOKEN}
PREFIX = "/internal/v1/rules/"
OLD = "# 预约规则\n## 预约资格\n普通预约资格旧版。"
NEW = OLD.replace("旧版", "新版")
BASELINE = {p.stem: p.read_text(encoding="utf-8") for p in sorted(DEFAULT_KNOWLEDGE_DIR.glob("*.md"))}


def sync_body(revision=1, docs=None, base=None, profile=PROFILE):
    if docs is None:
        docs = {"rules": OLD}
    documents = [
        dict(docId=name, versionNo=revision, markdown=md, contentSha256=content_sha256(md))
        for name, md in docs.items()
    ]
    return dict(
        revision=revision, baseRevision=base["revision"] if base else 0, documents=documents,
        indexProfile=profile, snapshotSha256=compute_snapshot_sha256(profile, documents),
        basePointManifest=base["pointManifest"] if base else [],
    )


def point_ids(result):
    return [p["physicalPointId"] for p in result["pointManifest"]]


def test_four_files_match_pre_change_chunks_field_for_field():
    chunks = load_rule_chunks()
    assert len(BASELINE) == 4 and len(chunks) == 17
    assert chunks == [c for doc, md in BASELINE.items() for c in chunk_markdown(doc, md)]
    serialized = json.dumps([asdict(c) for c in chunks], sort_keys=True).encode()
    assert sha256(serialized).hexdigest() == "ab17893a03d2b6bea0683861b242f83ee784daccbcf601faa40c1383848a53d6"


def test_canonical_hash_bytes_and_ascii_order():
    assert normalize_markdown(" \r\n甲\r乙\r\n丙\t") == "甲\n乙\n丙"
    assert content_sha256(" \r\n甲\r乙\r\n丙\t") == sha256("甲\n乙\n丙".encode()).hexdigest()
    assert current_index_profile("text-embedding-v4") == PROFILE
    docs = [dict(docId="a_1", versionNo=2, contentSha256="a"*64),
            dict(docId="a-1", versionNo=12, contentSha256="b"*64)]
    expected = f"profile:{PROFILE}\na-1|12|{'b'*64}\na_1|2|{'a'*64}"
    assert compute_snapshot_sha256(PROFILE, docs) == sha256(expected.encode()).hexdigest()


class GovernanceTests(IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.cfg = Settings(
            _env_file=None, rule_source_mode="managed", localhub_internal_token=TOKEN,
            dashscope_api_key="fake-key", dashscope_base_url="http://vector.test",
            rule_bm25_min_score=0, rule_bm25_min_coverage=0, rule_retrieval_mode="hybrid",
        )
        self.db = AsyncQdrantClient(":memory:")
        self.addAsyncCleanup(self.db.close)
        self.collection = self.cfg.qdrant_managed_collection
        self.batches = []
        self.fail_batch = None
        self.embed = AsyncDashScopeEmbeddingClient(self.cfg, transport=httpx.MockTransport(self.embedding))
        self.addAsyncCleanup(self.embed.aclose)
        self.committed = None
        self.java_calls = []
        self.java_error = None
        self.restart()

    def restart(self):
        self.store = ManagedRuleSnapshotStore()
        self.sync = RuleSyncCoordinator(self.cfg, self.store, qdrant_client=self.db, embedder=self.embed)
        self.client = RuleSnapshotClient(self.cfg, self.store, transport=httpx.MockTransport(self.java))
        self.addAsyncCleanup(self.client.aclose)
        self.dense = AsyncRulesRetriever(self.cfg, qdrant_client=self.db, embedder=self.embed)
        self.reranker = AsyncMock()
        self.reranker.rerank.side_effect = lambda q, texts, **kw: RerankResult([0.9]*len(texts), 5)
        self.searcher = HybridRulesRetriever(
            self.cfg, dense=self.dense, snapshot_client=self.client, reranker=self.reranker,
        )

    def embedding(self, request):
        assert "x-internal-token" not in request.headers
        inputs = json.loads(request.content)["input"]
        self.batches.append(inputs)
        if len(self.batches) == self.fail_batch:
            return httpx.Response(503)
        # 候选新版比分数为 0.8 的旧版更接近查询，检验过滤发生在 Top-K 之前。
        data = []
        for i, text in enumerate(inputs):
            vector = [0.8, 0.6] if "旧版" in text else [1.0, 0.0]
            data.append({"index": i, "embedding": vector + [0.0]*1022})
        return httpx.Response(200, json={"data": data})

    def java(self, request):
        assert request.method == "GET" and request.url.path == "/api/internal/rule-documents/active-snapshot"
        assert request.headers["X-Internal-Token"] == TOKEN and TOKEN not in str(request.url)
        tag = request.headers.get("If-None-Match")
        self.java_calls.append(tag)
        if self.java_error == "offline":
            raise httpx.ConnectError("offline")
        if self.java_error:
            return httpx.Response(self.java_error, headers={"Location": "http://other.test"})
        if self.committed is None:
            return httpx.Response(200, json=dict(initialized=False, revision=0, snapshotSha256=None,
                                                 indexProfile=None, documents=[], pointManifest=[]))
        etag = f'"rev-{self.committed["revision"]}-{self.committed["snapshotSha256"]}"'
        if tag == etag:
            return httpx.Response(304, headers={"ETag": etag})
        return httpx.Response(200, headers={"ETag": etag}, json=self.committed)

    async def prepare(self, revision=1, docs=None, base=None):
        body = sync_body(revision, docs, base, self.sync.profile)
        result = await self.sync.sync_prepare(SyncRequest.model_validate(body))
        return result, dict(initialized=True, revision=revision, indexProfile=self.sync.profile,
                            documents=body["documents"], snapshotSha256=body["snapshotSha256"],
                            pointManifest=result["pointManifest"])

    async def publish(self, revision=1, docs=None, base=None):
        result, self.committed = await self.prepare(revision, docs, base)
        await self.searcher.search_with_trace("预约资格", mode="bm25")
        return result

    async def gc(self, revision, ids=()):
        return await self.sync.gc(GCRequest(activeRevision=revision, protectedPhysicalPointIds=list(ids)))

    async def test_p01_replay_and_one_chunk_increment(self):
        first, _ = await self.prepare(1, BASELINE)
        assert [len(b) for b in self.batches] == [10, 7]
        assert first["summary"]["embeddingHttpBatches"] == 2 and not first["idempotentReplay"]
        replay, _ = await self.prepare(1, BASELINE)
        assert replay["idempotentReplay"] and replay["pointManifest"] == first["pointManifest"]
        assert replay["summary"]["embeddedChunks"] == replay["summary"]["embeddingHttpBatches"] == 0
        changed = {**BASELINE, "reservation-rules": BASELINE["reservation-rules"].rstrip()+"新增。"}
        second, _ = await self.prepare(2, changed, first)
        assert second["summary"] == dict(totalDocuments=4, totalChunks=17, reusedChunks=16,
                                         embeddedChunks=1, embeddingHttpBatches=1, newPoints=1, retiredPoints=1)
        assert [len(b) for b in self.batches] == [10, 7, 1]
        assert self.store.active_snapshot is None
        assert len(set(point_ids(first)) & set(point_ids(second))) == 16

    async def test_p02_conflict_for_prepared_and_active(self):
        _, active = await self.prepare()
        for committed in (False, True):
            if committed:
                self.committed = active
                await self.searcher.search_with_trace("预约", mode="bm25")
            with pytest.raises(RuleRequestError) as error:
                await self.prepare(1, {"rules": NEW})
            assert (error.value.status, error.value.code) == (409, "REVISION_HASH_CONFLICT")
        assert len(self.batches) == 1

    async def test_p03_restart_and_late_revision(self):
        await self.publish(3, {"rules": NEW})
        self.restart()
        await self.prepare(2)
        assert self.store.active_snapshot is None
        assert "新版" in (await self.searcher.search("预约"))[0]["text"]
        with pytest.raises(RuleRequestError) as error:
            await self.prepare(2)
        assert (error.value.status, error.value.code) == (409, "STALE_REVISION")
        assert self.store.active_snapshot.revision == 3

    async def test_p04_second_batch_failure_keeps_committed_searchable(self):
        await self.publish()
        self.fail_batch = len(self.batches) + 2
        with pytest.raises(EmbeddingError):
            await self.prepare(2, BASELINE)
        assert self.store.active_snapshot.revision == 1 and not self.store.candidates_by_revision
        assert "旧版" in (await self.searcher.search("预约资格"))[0]["text"]

    async def test_p05_recover_partial_writes_after_restart(self):
        self.fail_batch = 2
        with pytest.raises(EmbeddingError):
            await self.prepare(1, BASELINE)
        assert (await self.db.count(self.collection)).count == 10
        self.restart()
        result, _ = await self.prepare(1, BASELINE)
        assert result["idempotentReplay"] and result["summary"]["reusedChunks"] == 10
        assert result["summary"]["embeddedChunks"] == 7 and result["summary"]["embeddingHttpBatches"] == 1
        assert [len(b) for b in self.batches] == [10, 7, 7]
        assert (await self.db.count(self.collection)).count == 17

    async def test_p06_bm25_failure_after_upsert(self):
        old = await self.publish()
        with patch.object(LocalBM25Index, "from_chunks", side_effect=RuntimeError("bm25")):
            with pytest.raises(RuntimeError, match="bm25"):
                await self.prepare(2, {"rules": NEW}, old)
        assert self.store.active_snapshot.revision == 1 and not self.store.candidates_by_revision
        assert (await self.db.count(self.collection)).count == 2
        retry, _ = await self.prepare(2, {"rules": NEW}, old)
        assert retry["summary"]["embeddingHttpBatches"] == 0

    async def test_p07_all_modes_isolated_until_tx2_and_logical_citations(self):
        old = await self.publish()
        new, pending = await self.prepare(2, {"rules": NEW}, old)
        candidate = self.store.candidates_by_revision[2]
        logical = old["pointManifest"][0]["logicalPointId"]
        assert new["pointManifest"][0]["logicalPointId"] == logical
        assert point_ids(old) != point_ids(new)
        for mode in ("dense", "bm25", "hybrid", "hybrid_rerank"):
            result = await self.searcher.search_with_trace("预约资格", top_k=1, mode=mode)
            assert result.telemetry["snapshotRevision"] == 1
            assert result.hits[0]["citationId"] == logical and "旧版" in result.hits[0]["text"]
            if mode.startswith("hybrid"):
                assert result.telemetry["unionCount"] == 1
        assert self.java_calls == [None] + [f'"rev-1-{old["snapshotSha256"]}"']*4
        self.committed = pending
        assert "新版" in (await self.searcher.search("预约资格"))[0]["text"]
        assert self.store.active_snapshot is candidate and not self.store.candidates_by_revision
        assert candidate.logical_by_physical[point_ids(new)[0]] == logical
        with pytest.raises(TypeError):
            candidate.chunks_by_logical[logical] = None
        assert (await self.gc(2))["deletedPoints"] == 1

    async def test_p08_switch_while_dense_is_in_flight(self):
        old = await self.publish()
        new, pending = await self.prepare(2, {"rules": NEW}, old)
        started, resume = asyncio.Event(), asyncio.Event()
        original = self.db.query_points

        async def delayed(*args, **kwargs):
            assert kwargs["query_filter"].must[0].has_id == point_ids(old)
            started.set()
            await resume.wait()
            return await original(*args, **kwargs)

        with patch.object(self.db, "query_points", delayed):
            task = asyncio.create_task(self.searcher.search_with_trace("预约资格", mode="dense"))
            await asyncio.wait_for(started.wait(), 2)
            self.committed = pending
            await self.searcher.search_with_trace("预约资格", mode="bm25")
            assert await self.gc(2, point_ids(new)) == {"deletedPoints": 0, "protectedPoints": 2}
            resume.set()
            result = await task
        assert result.telemetry["snapshotRevision"] == 1 and "旧版" in result.hits[0]["text"]
        assert (await self.gc(2))["deletedPoints"] == 1

    async def test_p09_two_tools_per_turn_and_pin_reference_counts(self):
        old = await self.publish()
        a, b = [AgentRuntimeContext(None, "", name, rule_searcher=self.searcher) for name in ("a", "b")]

        async def tool(runtime):
            return await execute_rule_tool_with_trace("search_rules", {"query": "预约资格"}, runtime)

        first, trace = await tool(a)
        await tool(b)
        await self.publish(2, {"rules": NEW}, old)
        before = len(self.java_calls)
        second, again = await tool(a)
        assert len(self.java_calls) == before and first == second
        assert trace["snapshotRevision"] == again["snapshotRevision"] == 1
        assert "旧版" in second["data"]["hits"][0]["text"]
        a.rule_snapshot_pin.release()
        assert a.rule_snapshot_pin.snapshot is None
        assert (await self.gc(2))["deletedPoints"] == 0
        b.rule_snapshot_pin.release()
        assert (await self.gc(2))["deletedPoints"] == 1
        assert (await tool(a))[1]["snapshotRevision"] == 2
        a.rule_snapshot_pin.release()

    async def test_managed_app_graph_pins_once_and_releases_at_turn_end(self):
        first, self.committed = await self.prepare()
        _, next_snapshot = await self.prepare(2, {"rules": NEW}, first)
        self.cfg.agent_sqlite_path = Path(":memory:")
        self.cfg.rule_retrieval_mode = "bm25"

        class Model:
            def bind_tools(model, tools):
                model.calls = 0
                return model

            async def ainvoke(model, messages):
                model.calls += 1
                if model.calls > 1:
                    assert "旧版" in messages[-1].content and "新版" not in messages[-1].content
                    self.committed = next_snapshot
                if model.calls == 3:
                    return AIMessage(content="答复")
                return AIMessage(content="", tool_calls=[
                    {"id": str(uuid4()), "name": "search_rules", "args": {"query": "预约资格"}},
                ])

        app = create_app(self.cfg, transport=httpx.MockTransport(self.java), chat_model=Model())
        async with app.router.lifespan_context(app):
            searcher = app.state.rule_searcher
            runtime = AgentRuntimeContext(None, "", "turn", rule_searcher=searcher)
            result = await app.state.agent_graph.ainvoke(
                {"messages": [HumanMessage(content="预约资格")]},
                {"configurable": {"thread_id": "turn", "runtime": runtime}},
            )
            assert len(result["turn_citations"]) == 1
            assert result["turn_citations"][0]["citationId"] == first["pointManifest"][0]["logicalPointId"]
            assert self.java_calls == [None] and runtime.rule_snapshot_pin.snapshot is None
            assert "新版" in (await searcher.search("预约资格"))[0]["text"]
            assert app.state.rule_sync.store.protected_point_ids() == set(point_ids(next_snapshot))
            internal = searcher._snapshot_client._client
            assert internal is not app.state.http_client and not internal.follow_redirects
        assert internal.is_closed

    async def test_p10_fail_closed_without_file_or_cached_fallback(self):
        with patch.object(LocalBM25Index, "from_knowledge_dir", side_effect=AssertionError):
            self.restart()
        runtime = AgentRuntimeContext(None, "", "turn", rule_searcher=self.searcher)
        for error in (None, 304, 302, 401, 503, "offline"):
            self.java_error = error
            result, trace = await execute_rule_tool_with_trace("search_rules", {"query": "预约资格"}, runtime)
            assert result["error"]["code"] == "RULES_UNAVAILABLE"
            assert trace["outcome"] == "unavailable" and trace["snapshotRevision"] is None
        assert len(self.java_calls) == 6 and not self.batches
        self.java_error = None
        await self.publish()
        self.java_error = "offline"
        with pytest.raises(RuleSearchUnavailableError):
            await self.searcher.search("预约")
        self.java_error = None
        self.committed = None
        with pytest.raises(RuleSearchUnavailableError):
            await self.searcher.search("预约")

    async def test_p11_empty_snapshot_never_clears(self):
        previous = await self.publish()
        with pytest.raises(RuleRequestError) as error:
            await self.prepare(2, {}, previous)
        assert error.value.status == 422
        assert set(await self.sync.vectors.payloads(point_ids(previous))) == set(point_ids(previous))
        assert self.store.active_snapshot.revision == 1

    async def test_p12_archive_survives_gc_failure_and_rollback_gets_new_id(self):
        first = await self.publish(1, {"keep": OLD, "gone": NEW})
        current = await self.publish(2, {"keep": OLD}, first)
        with patch.object(self.db, "delete", side_effect=RuntimeError("delete failed")):
            with pytest.raises(RuntimeError, match="delete failed"):
                await self.gc(2)
        hits = await self.searcher.search("预约资格")
        assert len(hits) == 1 and hits[0]["source"].startswith("knowledge/keep.md")
        assert (await self.db.count(self.collection)).count == 2
        rollback = await self.publish(3, {"keep": OLD, "gone": NEW}, current)
        assert rollback["summary"]["embeddedChunks"] == 1
        assert len(set(point_ids(rollback)) - set(point_ids(first))) == 1
        assert (await self.gc(3))["deletedPoints"] == 1

    async def test_p13_model_change_invalidates_same_size_vectors(self):
        previous = await self.publish()
        self.cfg.embedding_model = "other-1024"
        self.restart()
        with pytest.raises(RuleSearchUnavailableError):
            await self.searcher.search("预约")
        current, _ = await self.prepare(2, base=previous)
        assert current["summary"]["embeddedChunks"] == 1
        assert point_ids(current) != point_ids(previous)
        assert current["indexProfile"] == "other-1024:1024:chunk-v1"

    async def test_p14_cancel_during_write_serializes_next_attempt(self):
        entered, unwinding, finish = asyncio.Event(), asyncio.Event(), asyncio.Event()
        real = self.db.upsert
        calls = 0

        async def blocked(*args, **kwargs):
            nonlocal calls
            assert kwargs["wait"] is True
            calls += 1
            if calls == 1:
                entered.set()
                try:
                    await asyncio.Event().wait()
                finally:
                    unwinding.set()
                    await finish.wait()
            return await real(*args, **kwargs)

        with patch.object(self.db, "upsert", blocked):
            task = asyncio.create_task(self.prepare())
            await asyncio.wait_for(entered.wait(), 2)
            task.cancel()
            await asyncio.wait_for(unwinding.wait(), 2)
            retry = asyncio.create_task(self.prepare())
            await asyncio.sleep(0)
            assert calls == 1 and len(self.batches) == 1 and not self.store.candidates_by_revision
            finish.set()
            with pytest.raises(asyncio.CancelledError):
                await task
            assert (await retry)[0]["status"] == "PREPARED"
        assert calls == 2 and (await self.db.count(self.collection)).count == 1

    async def test_sync_timeout_cancels_async_embedding_and_releases_lock(self):
        self.cfg.rule_sync_timeout_seconds = 0.05
        with patch.object(self.embed, "embed_documents") as embed:
            async def blocked(texts):
                await asyncio.Event().wait()
            embed.side_effect = blocked
            with pytest.raises(TimeoutError):
                await self.prepare()
        assert not self.store.candidates_by_revision and (await self.db.count(self.collection)).count == 0
        self.cfg.rule_sync_timeout_seconds = 2
        await self.prepare()

    async def test_missing_and_corrupt_base_points_are_not_reused(self):
        old, _ = await self.prepare(1, {"a": OLD, "b": OLD, "c": OLD, "d": OLD})
        ids = point_ids(old)
        await self.db.delete(self.collection, points_selector=[ids[0]], wait=True)
        for pid, key in zip(ids[1:], ["content_hash", "index_profile", "logical_point_id"], strict=True):
            await self.db.set_payload(self.collection, payload={key: "invalid"}, points=[pid], wait=True)
        next_result, _ = await self.prepare(2, {"a": OLD, "b": OLD, "c": OLD, "d": OLD}, old)
        assert next_result["summary"]["embeddedChunks"] == 4
        for p in next_result["pointManifest"]:
            name = f"localhub:rule-point:2:{PROFILE}:{p['logicalPointId']}:{p['contentHash']}"
            assert p["physicalPointId"] == str(uuid5(NAMESPACE_URL, name))
        assert set(ids).isdisjoint(point_ids(next_result))

    async def test_gc_respects_external_active_candidate_and_managed_marker(self):
        await self.publish()
        await self.prepare(2, {"rules": NEW})
        ids = [str(uuid4()) for _ in range(4)]
        await self.db.upsert(self.collection, points=[
            models.PointStruct(id=pid, vector=[1.0]*1024, payload={"managed": value})
            for pid, value in zip(ids, [True, True, False, "true"], strict=True)
        ], wait=True)
        assert await self.gc(1, [ids[0]]) == {"deletedPoints": 1, "protectedPoints": 3}
        assert set(await self.sync.vectors.payloads(ids)) == {ids[0], ids[2], ids[3]}
        assert (await self.db.count(self.collection)).count == 5

    async def test_collection_must_be_1024_cosine(self):
        for size, distance in [(768, models.Distance.COSINE), (1024, models.Distance.DOT)]:
            await self.db.create_collection(self.collection, vectors_config=models.VectorParams(size=size, distance=distance))
            with pytest.raises(CollectionConfigError):
                await self.prepare()
            await self.db.delete_collection(self.collection)
        assert not self.batches

    async def test_corrupt_java_response_cannot_promote_candidate(self):
        await self.publish()
        _, self.committed = await self.prepare(2, {"rules": NEW})
        for changes in ({"pointManifest": []}, {"snapshotSha256": "0"*64}, {"indexProfile": "wrong"},
                        {"documents": []}, {"documents": [dict(self.committed["documents"][0], markdown=OLD)]}):
            with patch.dict(self.committed, changes), pytest.raises(RuleSearchUnavailableError):
                await self.searcher.search("预约")
            assert self.store.active_snapshot.revision == 1
        assert (await self.searcher.search_with_trace("预约")).telemetry["snapshotRevision"] == 2

    async def test_trace_whitelist_on_tool_and_sqlite_read(self):
        await self.publish(7)
        trace = (await self.searcher.search_with_trace("预约")).telemetry
        for invalid in (True, -1, "7", None):
            assert sanitize_retrieval(dict(trace, snapshotRevision=invalid))["snapshotRevision"] is None
        async with aiosqlite.connect(":memory:") as db:
            store = ConversationStore(db)
            await store.initialize()
            cid = (await store.create_conversation("1"))["conversationId"]
            collector = TraceCollector("req", cid)
            collector.record_tool("search_rules", {}, 0, status="success", retrieval=dict(trace, secret=TOKEN))
            turn = collector.build(message_id=None, status="success", degraded=False, error_category=None)
            assert TOKEN not in repr(turn)
            turn["tools"][0]["retrieval"]["secret"] = TOKEN
            await store.record_trace(cid, "1", turn)
            detail = await store.get_conversation_detail(cid, "1", include_traces=True)
            assert TOKEN not in repr(detail)
            assert detail["traces"][0]["tools"][0]["retrieval"]["snapshotRevision"] == 7

    async def test_gc_prunes_retired_candidates_without_intermediate_query(self):
        first, _ = await self.prepare(1, {"keep": OLD, "gone": NEW})
        second, self.committed = await self.prepare(2, {"keep": OLD}, first)
        assert (await self.db.count(self.collection)).count == 2
        gc = await self.gc(2, point_ids(second))
        assert gc == {"deletedPoints": 1, "protectedPoints": 1}
        assert (await self.db.count(self.collection)).count == 1
        assert self.store.active_snapshot is not None and self.store.active_snapshot.revision == 2
        assert not self.store.candidates_by_revision


@pytest.fixture(scope="module")
def routes(tmp_path_factory):
    cfg = Settings(
        _env_file=None, agent_sqlite_path=tmp_path_factory.mktemp("rules") / "db.sqlite",
        localhub_internal_token=TOKEN, dashscope_api_key="fake", dashscope_base_url="http://vector.test",
    )
    assert cfg.rule_source_mode == "files" and cfg.qdrant_managed_collection == "localhub_rules_managed"
    assert cfg.rule_sync_timeout_seconds == 90.0
    assert TOKEN not in repr(cfg) + cfg.model_dump_json() + repr(cfg.safe_summary())
    assert "localhub_internal_token" not in cfg.model_dump()

    def public(request):
        assert "x-internal-token" not in request.headers
        return httpx.Response(200)

    def embedding(request):
        assert "x-internal-token" not in request.headers
        return httpx.Response(200, json={"data": [{"index": 0, "embedding": [1.0]*1024}]})

    with (
        patch("app.rag.sync.create_async_qdrant_client", side_effect=lambda cfg: AsyncQdrantClient(":memory:")),
        patch("app.rag.sync.AsyncDashScopeEmbeddingClient", side_effect=lambda cfg: AsyncDashScopeEmbeddingClient(
            cfg, transport=httpx.MockTransport(embedding),
        )),
        TestClient(create_app(cfg, transport=httpx.MockTransport(public))) as client,
    ):
        assert TOKEN not in client.get("/health").text
        assert client.get("/health/dependencies").status_code == 200
        yield client


@pytest.mark.parametrize("route", ["preview", "sync", "gc"])
def test_auth_before_body_stream_and_json(routes, route, monkeypatch):
    path = PREFIX + route
    oversized = b"x"*2097153
    for headers in ({}, {"X-Internal-Token": "wrong"}):
        assert routes.post(path, content=oversized, headers=headers).status_code == 401
    with monkeypatch.context() as ctx:
        ctx.setattr(routes.app.state.settings, "localhub_internal_token", None)
        assert routes.post(path, content=b"{", headers=HEADERS).status_code == 503
    assert routes.post(path, content=oversized, headers={**HEADERS, "Content-Length": "1"}).status_code == 413
    assert routes.post(path, content=iter([oversized[:100], oversized[100:]]), headers=HEADERS).status_code == 413
    assert routes.post(path, content=oversized[:-1], headers=HEADERS).status_code == 422
    assert routes.post(path, content=b"{", headers=HEADERS).status_code == 422


def test_preview_sync_gc_wire_format_and_errors(routes):
    preview = routes.post(PREFIX+"preview", json=dict(docId="rules", markdown=OLD), headers=HEADERS)
    chunk = chunk_markdown("rules", OLD)[0]
    assert preview.status_code == 200
    assert preview.json() == {
        "docId": "rules", "title": "预约规则", "chunkCount": 1, "contentSha256": content_sha256(OLD),
        "indexProfile": PROFILE, "chunks": [dict(
            logicalPointId=chunk.point_id, sectionAnchor="预约资格", chunkIndex=0,
            title=chunk.title, source=chunk.source, contentHash=chunk.content_hash,
        )],
    }
    body = sync_body()
    response = routes.post(PREFIX+"sync", json=body, headers=HEADERS)
    assert response.status_code == 200
    data = response.json()
    assert set(data) == {"revision", "snapshotSha256", "indexProfile", "status", "idempotentReplay",
                         "summary", "pointManifest"}
    assert data["status"] == "PREPARED" and data["revision"] == 1 and not data["idempotentReplay"]
    assert data["snapshotSha256"] == body["snapshotSha256"] and data["indexProfile"] == PROFILE
    assert set(data["pointManifest"][0]) == {"logicalPointId", "physicalPointId", "contentHash", "docId"}
    assert routes.app.state.rule_sync.store.active_snapshot is None
    conflict = routes.post(PREFIX+"sync", json=sync_body(1, {"rules": NEW}), headers=HEADERS)
    assert conflict.status_code == 409 and conflict.json()["errorCode"] == "REVISION_HASH_CONFLICT"
    gc = routes.post(PREFIX+"gc", json=dict(activeRevision=0, protectedPhysicalPointIds=[]), headers=HEADERS)
    assert gc.status_code == 200 and gc.json() == {"deletedPoints": 0, "protectedPoints": 1}


def sections(count):
    return "# 标题\n" + "".join(f"## s{i}\n正文\n" for i in range(count))


@pytest.mark.parametrize(("doc_id", "md", "status"), [
    ("a"*64, "# "+"字"*160+"\n## "+"节"*120+"\n正文", 200),
    ("a"*65, OLD, 422), ("Rules", OLD, 422), ("../rules", OLD, 422),
    ("a", "# "+"字"*161+"\n## 标题\n正文", 422),
    ("a", "# 标题\n## "+"字"*121+"\n正文", 422),
    ("a", "没有标题", 422), ("a", "# 标题\n## 空", 422),
    ("a", sections(128), 200), ("a", sections(129), 422),
    ("a", OLD+" "*(65536-len(OLD.encode())), 200),
    ("a", OLD+" "*(65537-len(OLD.encode())), 413),
], ids=["max", "long-id", "case", "path", "title", "section", "missing", "empty",
        "128-chunks", "129-chunks", "64KiB", "over-64KiB"])
def test_preview_limits(routes, doc_id, md, status):
    response = routes.post(PREFIX+"preview", json=dict(docId=doc_id, markdown=md), headers=HEADERS)
    assert response.status_code == status
    if status == 422:
        assert set(response.json()) == {"errorCode", "message"}
        assert response.json()["errorCode"] == "INVALID_RULE_MARKDOWN"


@pytest.mark.parametrize(("change", "status", "code"), [
    (dict(indexProfile="other"), 422, "INDEX_PROFILE_MISMATCH"),
    (dict(snapshotSha256="f"*64), 422, "SNAPSHOT_HASH_MISMATCH"),
    (dict(documents=[dict(sync_body(9)["documents"][0], markdown=NEW)]), 422, "SNAPSHOT_HASH_MISMATCH"),
    (dict(documents=[]), 422, "INVALID_RULE_DOCUMENTS"),
    (dict(documents=sync_body(9)["documents"]*2), 422, "INVALID_RULE_DOCUMENTS"),
    (sync_body(9, {str(i): OLD for i in range(33)}), 413, "PAYLOAD_TOO_LARGE"),
    (sync_body(9, {str(i): OLD+" "*62000 for i in range(17)}), 413, "PAYLOAD_TOO_LARGE"),
    (sync_body(9, {str(i): sections(103) for i in range(5)}), 413, "PAYLOAD_TOO_LARGE"),
], ids=["profile", "snapshot", "content", "empty", "duplicate", "documents", "bytes", "chunks"])
def test_sync_rejects_invalid_snapshot_before_io(routes, change, status, code):
    with patch.object(routes.app.state.rule_sync.vectors, "ensure_collection", side_effect=AssertionError):
        response = routes.post(PREFIX+"sync", json={**sync_body(9), **change}, headers=HEADERS)
    assert response.status_code == status and response.json()["errorCode"] == code


def test_cli_refuses_managed_collection_before_connect(monkeypatch, capsys):
    monkeypatch.setattr(sys, "argv", ["ingest_rules.py"])
    monkeypatch.setattr(ingest_rules, "Settings", lambda: Settings(
        _env_file=None, qdrant_collection="custom", qdrant_managed_collection="custom",
    ))
    monkeypatch.setattr(ingest_rules, "create_qdrant_client", lambda _: pytest.fail("unexpected write"))
    assert ingest_rules.main() == 1
    assert "QDRANT_MANAGED_COLLECTION" in capsys.readouterr().err
