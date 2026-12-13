import asyncio
from collections.abc import Sequence
from dataclasses import dataclass
from pathlib import Path
from time import perf_counter
from typing import Literal, Protocol, TypedDict, get_args, runtime_checkable

import httpx

from app.config import RetrievalMode, Settings

from .bm25 import BM25Candidate, LocalBM25Index, chunk_hit
from .chunking import DEFAULT_KNOWLEDGE_DIR
from .reranker import AsyncDashScopeReranker, RerankError
from .rules_store import (
    AsyncRulesRetriever, DenseCandidate, RuleSearcher, RuleSearchHit, RuleSearchUnavailableError, StageError,
)


class RetrievalTrace(TypedDict):
    requestedMode: RetrievalMode
    actualPath: str
    degraded: bool
    fallbackReasons: list[str]
    rerankStatus: Literal["ok", "failed", "skipped", "not_enabled"]
    embeddingMs: int | None
    qdrantMs: int | None
    bm25Ms: int | None
    rerankMs: int | None
    denseCount: int | None
    bm25Count: int | None
    unionCount: int | None
    rerankInputCount: int | None
    returnedCount: int
    rerankTotalTokens: int | None
    outcome: Literal["matched", "no_evidence", "unavailable"]


@dataclass(frozen=True)
class CandidateDiagnostics:
    # None 表示检索器没有提供这一路诊断，空序列表示实际召回 0 条。
    dense: Sequence[str] | None = None
    bm25: Sequence[str] | None = None
    rrf: Sequence[str] | None = None


@dataclass(frozen=True)
class RuleSearchOutcome:
    hits: list[RuleSearchHit]
    telemetry: RetrievalTrace
    candidate_diagnostics: CandidateDiagnostics


@runtime_checkable
class TraceableRuleSearcher(RuleSearcher, Protocol):
    async def search_with_trace(
        self, query: str, *, top_k: int = 4, min_score: float | None = None,
        mode: RetrievalMode | None = None, budget_seconds: float | None = None,
    ) -> RuleSearchOutcome: ...


def _rrf(dense: list[DenseCandidate], lexical: list[BM25Candidate], k: int) -> list[RuleSearchHit]:
    scores = {}
    hits = {}
    for candidate in dense:
        pid = candidate.hit["citationId"]
        scores[pid] = 1 / (k + candidate.rank)
        hits[pid] = candidate.hit
    for match in lexical:
        pid = match.chunk.point_id
        scores[pid] = scores.get(pid, 0) + 1 / (k + match.rank)
        hits[pid] = chunk_hit(match.chunk, match.score)
    # 同分沿用首次出现顺序，优先 Dense。融合得分不覆盖原始分数。
    return [{**hits[pid], "score": scores[pid]} for pid in sorted(scores, key=scores.get, reverse=True)]


def _initial_trace(mode: RetrievalMode) -> RetrievalTrace:
    return RetrievalTrace(
        requestedMode=mode, actualPath=mode, degraded=False, fallbackReasons=[],
        rerankStatus="skipped" if mode == "hybrid_rerank" else "not_enabled",
        embeddingMs=None, qdrantMs=None, bm25Ms=None, rerankMs=None,
        denseCount=None, bm25Count=None, unionCount=None, rerankInputCount=None,
        returnedCount=0, rerankTotalTokens=None, outcome="no_evidence",
    )


def _degrade(trace: RetrievalTrace, reason: str) -> None:
    trace["degraded"] = True
    if reason not in trace["fallbackReasons"]:
        trace["fallbackReasons"].append(reason)


class HybridRulesRetriever:
    def __init__(
        self, settings: Settings, *, dense: AsyncRulesRetriever | None = None,
        bm25_index: LocalBM25Index | None = None, knowledge_dir: Path = DEFAULT_KNOWLEDGE_DIR,
        reranker: AsyncDashScopeReranker | None = None,
    ) -> None:
        self._settings = settings
        self._owns_dense = dense is None
        self._dense = dense if dense is not None else AsyncRulesRetriever(settings)
        self._owns_reranker = reranker is None
        self._reranker = reranker
        self.bm25_unavailable_reason = None
        try:
            self._index = bm25_index or LocalBM25Index.from_knowledge_dir(knowledge_dir)
        except (ValueError, OSError):
            self._index = None
            self.bm25_unavailable_reason = "BM25_INDEX_UNAVAILABLE"

    async def aclose(self) -> None:
        try:
            if self._owns_reranker and self._reranker is not None:
                await self._reranker.aclose()
        finally:
            if self._owns_dense:
                await self._dense.aclose()

    async def search(
        self, query: str, *, top_k: int = 4, min_score: float | None = None,
    ) -> list[RuleSearchHit]:
        return (await self.search_with_trace(query, top_k=top_k, min_score=min_score)).hits

    async def search_with_trace(
        self, query: str, *, top_k: int = 4, min_score: float | None = None,
        mode: RetrievalMode | None = None, budget_seconds: float | None = None,
        dense_unthresholded: bool = False, dense_rerank_only: bool = False, rerank_all: bool = False,
        recall_limit: int | None = None,
    ) -> RuleSearchOutcome:
        cfg = self._settings
        mode = cfg.rule_retrieval_mode if mode is None else mode
        if mode not in get_args(RetrievalMode):
            raise ValueError("未知检索模式")
        budget = cfg.rule_retrieval_timeout_seconds
        if budget_seconds is not None:
            budget = min(budget, budget_seconds)
        deadline = perf_counter() + budget
        trace = _initial_trace(mode)
        dense_sources = bm25_sources = rrf_sources = None

        def finish(hits: list[RuleSearchHit], path: str) -> RuleSearchOutcome:
            selected = hits[:top_k]
            trace.update(actualPath=path, returnedCount=len(selected), outcome="matched" if selected else "no_evidence")
            return RuleSearchOutcome(selected, trace, CandidateDiagnostics(dense_sources, bm25_sources, rrf_sources))

        def unavailable() -> RuleSearchUnavailableError:
            trace.update(actualPath="unavailable", outcome="unavailable")
            return RuleSearchUnavailableError(telemetry=trace)

        query = query.strip()
        if not query:
            return finish([], mode)
        if not 1 <= top_k <= 20:
            raise ValueError("top_k 必须在 1 到 20 之间")
        if budget <= 0:
            _degrade(trace, "RETRIEVAL_BUDGET_EXHAUSTED")
            raise unavailable()

        index = self._index
        limit = recall_limit or (top_k if mode == "dense" else cfg.rule_recall_limit)
        threshold = cfg.rule_min_score if min_score is None else min_score
        dense: list[DenseCandidate] = []
        failed_stage = None
        if mode != "bm25" and not rerank_all:
            try:
                result = await self._dense.recall_dense(
                    query, limit=limit, min_score=None if dense_unthresholded else threshold,
                    embedding_timeout=cfg.rule_embedding_timeout_seconds,
                    qdrant_timeout=cfg.rule_qdrant_timeout_seconds, deadline=deadline,
                )
            except StageError as error:
                trace.update(embeddingMs=error.embedding_ms, qdrantMs=error.qdrant_ms)
                _degrade(trace, error.reason)
                if perf_counter() >= deadline:
                    _degrade(trace, "RETRIEVAL_BUDGET_EXHAUSTED")
                if mode == "dense" or dense_rerank_only:
                    raise unavailable() from None
                failed_stage = error.stage
            else:
                dense = result.candidates
                trace.update(embeddingMs=result.embedding_ms, qdrantMs=result.qdrant_ms, denseCount=len(dense))
                dense_sources = [c.hit["source"] for c in dense]
                if mode == "dense":
                    return finish([c.hit for c in dense], "dense")

        lexical: list[BM25Candidate] = []
        if not dense_rerank_only:
            if index is None:
                _degrade(trace, "BM25_INDEX_UNAVAILABLE")
                if mode == "bm25" or failed_stage or rerank_all:
                    raise unavailable()
            elif not rerank_all:
                start = perf_counter()
                if mode == "bm25" or failed_stage:
                    limit = len(index.chunks_by_id)
                lexical = index.recall(query, limit)
                trace.update(bm25Ms=int((perf_counter() - start) * 1000), bm25Count=len(lexical))
                bm25_sources = [c.chunk.source for c in lexical]

        strong = [
            chunk_hit(c.chunk, c.score) for c in lexical
            if c.admitted(cfg.rule_bm25_min_score, cfg.rule_bm25_min_coverage)
        ]
        if mode == "bm25":
            return finish(strong, "bm25")

        # 先核对整批版本，再建立可回退的基线，避免混用两版条款。
        if any(
            not c.content_hash or index is not None and (
                (chunk := index.chunks_by_id.get(c.hit["citationId"])) is None
                or chunk.content_hash != c.content_hash
            ) for c in dense
        ):
            _degrade(trace, "CORPUS_VERSION_MISMATCH")
            if index is None or dense_rerank_only:
                raise unavailable()
            dense_sources = None
            return finish(strong, "bm25_degraded")

        dense_baseline_hits = [c.hit for c in dense if c.hit["score"] > threshold]
        if failed_stage == "embedding" or (failed_stage and mode == "hybrid"):
            return finish(strong, "bm25_degraded")
        if rerank_all:
            candidates = [chunk_hit(chunk, 0.0) for chunk in index.chunks_by_id.values()]
            path = "all_rerank"
        elif failed_stage == "qdrant":
            candidates = [chunk_hit(c.chunk, c.score) for c in lexical]
            path = "bm25_rerank_degraded"
        elif index is None or dense_rerank_only:
            if mode == "hybrid":
                return finish(dense_baseline_hits, "dense_degraded")
            candidates = [c.hit for c in dense]
            path = "dense_rerank" if dense_rerank_only else "dense_rerank_degraded"
        else:
            candidates = _rrf(dense, lexical, cfg.rule_rrf_k)
            trace["unionCount"] = len(candidates)
            rrf_sources = [hit["source"] for hit in candidates]
            if mode == "hybrid":
                admitted = {hit["citationId"] for hit in dense_baseline_hits + strong}
                return finish([h for h in candidates if h["citationId"] in admitted], "hybrid")
            path = "hybrid_rerank"

        if not rerank_all:
            candidates = candidates[:cfg.rule_rerank_candidate_limit]
        if not candidates:
            return finish([], path)
        ranked = await self._rerank(query, candidates, trace, deadline)
        if ranked is not None:
            return finish(ranked, path)
        if rerank_all:
            raise unavailable()
        if failed_stage:
            return finish(strong, "bm25_degraded")
        return finish(dense_baseline_hits, "dense_fallback")

    async def _rerank(
        self, query: str, candidates: list[RuleSearchHit], trace: RetrievalTrace, deadline: float,
    ) -> list[RuleSearchHit] | None:
        cfg = self._settings
        if perf_counter() >= deadline:
            _degrade(trace, "RETRIEVAL_BUDGET_EXHAUSTED")
            return None
        if self._reranker is None:
            self._reranker = AsyncDashScopeReranker(cfg)
        start = perf_counter()
        timeout = min(cfg.rule_rerank_timeout_seconds, deadline - start)
        if timeout <= 0:
            _degrade(trace, "RETRIEVAL_BUDGET_EXHAUSTED")
            return None
        trace["rerankInputCount"] = len(candidates)
        try:
            async with asyncio.timeout(timeout):
                result = await self._reranker.rerank(query, [h["text"] for h in candidates], timeout_seconds=timeout)
        except (RerankError, TimeoutError, httpx.HTTPError) as exc:
            trace["rerankStatus"] = "failed"
            if isinstance(exc, RerankError):
                _degrade(trace, exc.reason)
            elif isinstance(exc, (TimeoutError, httpx.TimeoutException)):
                _degrade(trace, "RERANK_TIMEOUT")
            else:
                _degrade(trace, "RERANK_UPSTREAM_ERROR")
            if perf_counter() >= deadline:
                _degrade(trace, "RETRIEVAL_BUDGET_EXHAUSTED")
            return None
        finally:
            trace["rerankMs"] = int((perf_counter() - start) * 1000)
        trace.update(rerankStatus="ok", rerankTotalTokens=result.total_tokens)
        threshold = cfg.rule_rerank_min_score
        ranked = [
            {**hit, "score": score} for hit, score in zip(candidates, result.scores, strict=True)
            if threshold is None or score >= threshold
        ]
        return sorted(ranked, key=lambda h: h["score"], reverse=True)
