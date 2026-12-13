import asyncio
from collections.abc import Sequence
from dataclasses import dataclass
from itertools import batched
from math import ceil, isfinite
from time import perf_counter
from typing import TYPE_CHECKING, Literal, Protocol, TypedDict
from uuid import UUID

import httpx
from qdrant_client import AsyncQdrantClient, QdrantClient, models
from qdrant_client.http.exceptions import ResponseHandlingException, UnexpectedResponse

from app.config import Settings

from .chunking import RuleChunk
from .embeddings import EMBEDDING_DIMENSIONS, AsyncDashScopeEmbeddingClient, EmbeddingClient, EmbeddingError

if TYPE_CHECKING:
    from .retrieval import RetrievalTrace

_UNSET = object()

_RULES_UNAVAILABLE_MESSAGE = "公开规则知识库当前暂不可用，请稍后重试。"


# 单条规则命中结果
class RuleSearchHit(TypedDict):
    citationId: str
    title: str
    source: str
    excerpt: str
    text: str
    score: float


class RuleSearchUnavailableError(RuntimeError):
    def __init__(self, message: str = _RULES_UNAVAILABLE_MESSAGE, *, telemetry: "RetrievalTrace | None" = None):
        super().__init__(message)
        self.telemetry = telemetry


@dataclass(frozen=True)
class DenseCandidate:
    hit: RuleSearchHit
    content_hash: str | None
    rank: int


@dataclass(frozen=True)
class DenseRecallResult:
    candidates: list[DenseCandidate]
    embedding_ms: int
    qdrant_ms: int


class StageError(RuntimeError):
    def __init__(self, stage: Literal["embedding", "qdrant"], reason: str):
        super().__init__(reason)
        self.stage = stage
        self.reason = reason
        self.embedding_ms: int | None = None
        self.qdrant_ms: int | None = None


class RuleSearcher(Protocol):
    async def search(
        self,
        query: str,
        *,
        top_k: int = 4,
        min_score: float | None = None,
    ) -> list[RuleSearchHit]: ...


class IngestSummary(TypedDict):
    collection: str
    total_chunks: int
    inserted: int
    updated: int
    skipped: int
    deleted: int
    embedded_chunks: int
    embedding_calls: int  # 对 embed_documents 的调用次数，HTTP 分批由嵌入客户端负责

# 集合配置错误
class CollectionConfigError(ValueError):
    pass

# 创建客户端的连接
def create_qdrant_client(settings: Settings) -> QdrantClient:
    return QdrantClient(
        url=str(settings.qdrant_url),
        trust_env=False,
        timeout=ceil(settings.request_timeout_seconds),
    )


# 规则向量库
class RulesVectorStore:
    def __init__(
        self,
        client: QdrantClient,
        collection_name: str,
        vector_size: int = EMBEDDING_DIMENSIONS,
    ) -> None:
        self._client = client
        self.collection_name = collection_name
        self.vector_size = vector_size

    # 建立或核对规则库
    def ensure_collection(self) -> None:
        if not self._client.collection_exists(self.collection_name):
            created = self._client.create_collection(
                self.collection_name,
                vectors_config=models.VectorParams(size=self.vector_size, distance=models.Distance.COSINE),
            )
            if not created:
                raise RuntimeError("Qdrant 未确认规则集合创建成功")
            return

        vectors = self._client.get_collection(self.collection_name).config.params.vectors
        if (not isinstance(vectors, models.VectorParams)
                or vectors.size != self.vector_size or vectors.distance != models.Distance.COSINE):
            raise CollectionConfigError(
                f"Qdrant 集合 {self.collection_name} 必须使用单个未命名的 {self.vector_size} 维 Cosine 向量。"
                "请将 QDRANT_COLLECTION 配置为新集合，或先迁移现有数据。"
            )

    # 游标分页扫描全表
    def _existing_hashes(self) -> dict[str, str | None]:
        existing = {}
        offset = None
        while True:
            points, offset = self._client.scroll(
                self.collection_name,
                offset=offset,
                with_payload=["content_hash"],
                with_vectors=False,
                limit=100,
            )
            for point in points:
                existing[str(point.id)] = (point.payload or {}).get("content_hash")
            if offset is None:
                return existing

    # 幂等增量导入，更新、删除
    def ingest(self, chunks: Sequence[RuleChunk], embedder: EmbeddingClient) -> IngestSummary:
        if not chunks:
            raise ValueError("规则切片不能为空，已拒绝执行以保护现有索引")
        current_ids = {chunk.point_id for chunk in chunks}
        if len(current_ids) != len(chunks):
            raise ValueError("规则切片 ID 必须唯一")

        self.ensure_collection()
        existing = self._existing_hashes()
        to_upsert = [chunk for chunk in chunks if existing.get(chunk.point_id) != chunk.content_hash] # 需要更新和新插入的块
        inserted = sum(chunk.point_id not in existing for chunk in to_upsert) # 仅取出需要新插入的块，便于区分

        if to_upsert:
            vectors = embedder.embed_documents([chunk.text for chunk in to_upsert])
            points = [models.PointStruct(
                id=chunk.point_id,
                vector=vector,
                payload={
                    "doc_id": chunk.doc_id,
                    "section_anchor": chunk.section_anchor,
                    "chunk_index": chunk.chunk_index,
                    "content_hash": chunk.content_hash,
                    "title": chunk.title,
                    "source": chunk.source,
                    "text": chunk.text,
                },
            ) for chunk, vector in zip(to_upsert, vectors, strict=True)]
            
            result = self._client.upsert(self.collection_name, points=points, wait=True)
            if result.status != models.UpdateStatus.COMPLETED:
                raise RuntimeError("Qdrant 未确认规则切片写入完成")

        stale_ids = sorted(set(existing) - current_ids)
        if stale_ids:
            # Qdrant 的数字 ID 需要按整数删除，规则切片则统一使用 UUID
            stale_points: list[models.ExtendedPointId] = [int(point_id) if point_id.isdecimal() else point_id for point_id in stale_ids]
            
            result = self._client.delete(
                self.collection_name,
                points_selector=models.PointIdsList(points=stale_points),
                wait=True,
            )
            if result.status != models.UpdateStatus.COMPLETED:
                raise RuntimeError("Qdrant 未确认过期规则切片删除完成")

        return IngestSummary(
            collection=self.collection_name,
            total_chunks=len(chunks),
            inserted=inserted,
            updated=len(to_upsert) - inserted,
            skipped=len(chunks) - len(to_upsert),
            deleted=len(stale_ids),
            embedded_chunks=len(to_upsert),
            embedding_calls=int(bool(to_upsert)),
        )

    def search(
        self,
        query: str,
        embedder: EmbeddingClient,
        *,
        top_k: int = 4,
        min_score: float | None = None,
    ) -> list[RuleSearchHit]:
        query = query.strip()
        if not query:
            return []
        if not 1 <= top_k <= 20:
            raise ValueError("top_k 必须在 1 到 20 之间")

        # 向量召回
        points = self._client.query_points(
            self.collection_name,
            query=embedder.embed_query(query),
            limit=top_k,
            score_threshold=min_score,
            with_payload=True,
        ).points

        return _format_hits(points)


def _format_hits(points: Sequence[models.ScoredPoint]) -> list[RuleSearchHit]:
    return [candidate.hit for candidate in _format_candidates(points)]


def _format_candidates(points: Sequence[models.ScoredPoint]) -> list[DenseCandidate]:
    hits = []
    for point in sorted(points, key=lambda point: point.score, reverse=True): # 按余弦分降序保底排序
        payload = point.payload
        if not isinstance(payload, dict):
            raise ValueError("规则切片载荷无效")
        text = payload["text"]
        title = payload["title"]
        source = payload["source"]
        if not all(isinstance(value, str) and value.strip() for value in (text, title, source)):
            raise ValueError("规则切片字段无效")
        point_id = payload.get("logical_point_id", point.id)
        if not (
            type(point_id) is int
            or isinstance(point_id, UUID)
            or isinstance(point_id, str) and point_id.strip()
        ):
            raise ValueError("规则切片 ID 无效")
        score = point.score
        if type(score) not in (int, float) or not isfinite(score):
            raise ValueError("规则切片分数无效")
        body = text.partition("\n")[2] # 去除标题头，只取正文
        hit = RuleSearchHit(
            citationId=str(point_id),
            title=title,
            source=source,
            excerpt=" ".join(body.split())[:220],
            text=text,
            score=float(score),
        )
        digest = payload.get("content_hash")
        hits.append(DenseCandidate(hit, digest if isinstance(digest, str) else None, len(hits) + 1))
    return hits


def create_async_qdrant_client(settings: Settings) -> AsyncQdrantClient:
    return AsyncQdrantClient(
        url=str(settings.qdrant_url),
        trust_env=False,
        timeout=ceil(settings.rule_qdrant_timeout_seconds),
        check_compatibility=False,
    )


class ManagedRulesVectorStore:
    def __init__(self, client: AsyncQdrantClient, collection: str):
        self.client = client
        self.collection = collection

    async def ensure_collection(self) -> None:
        if not await self.client.collection_exists(self.collection):
            created = await self.client.create_collection(
                self.collection,
                vectors_config=models.VectorParams(size=EMBEDDING_DIMENSIONS, distance=models.Distance.COSINE),
            )
            if not created:
                raise RuntimeError("Qdrant 未确认治理集合创建成功")
            return
        vectors = (await self.client.get_collection(self.collection)).config.params.vectors
        if (not isinstance(vectors, models.VectorParams) or vectors.size != EMBEDDING_DIMENSIONS
                or vectors.distance != models.Distance.COSINE):
            raise CollectionConfigError("治理集合必须使用单个未命名的 1024 维 Cosine 向量")

    async def payloads(self, ids: Sequence[str]) -> dict[str, dict]:
        payloads = {}
        for batch in batched(ids, 128):
            points = await self.client.retrieve(
                self.collection, ids=list(batch), with_vectors=False,
                with_payload=["content_hash", "logical_point_id", "index_profile", "managed"],
            )
            payloads.update((str(p.id), p.payload or {}) for p in points)
        return payloads

    async def upsert(self, batch: Sequence[tuple[str, RuleChunk]], vectors: list[list[float]], profile: str) -> None:
        points = [
            models.PointStruct(id=pid, vector=vector, payload={
                "managed": True, "index_profile": profile, "logical_point_id": chunk.point_id,
                "doc_id": chunk.doc_id, "section_anchor": chunk.section_anchor, "chunk_index": chunk.chunk_index,
                "content_hash": chunk.content_hash, "title": chunk.title, "source": chunk.source, "text": chunk.text,
            })
            for (pid, chunk), vector in zip(batch, vectors, strict=True)
        ]
        result = await self.client.upsert(self.collection, points=points, wait=True)
        if result.status != models.UpdateStatus.COMPLETED:
            raise RuntimeError("Qdrant 未确认治理切片写入完成")

    async def delete_unprotected(self, protected: set[str]) -> int:
        offset = None
        deleted = 0
        while True:
            points, offset = await self.client.scroll(
                self.collection, offset=offset, limit=128, with_payload=["managed"], with_vectors=False,
                scroll_filter=models.Filter(must=[
                    models.FieldCondition(key="managed", match=models.MatchValue(value=True)),
                ]),
            )
            stale = [p.id for p in points if (p.payload or {}).get("managed") is True and str(p.id) not in protected]
            if stale:
                result = await self.client.delete(
                    self.collection, points_selector=models.PointIdsList(points=stale), wait=True,
                )
                if result.status != models.UpdateStatus.COMPLETED:
                    raise RuntimeError("Qdrant 未确认治理切片删除完成")
                deleted += len(stale)
            if offset is None:
                return deleted


# 异步检索服务类
class AsyncRulesRetriever:
    def __init__(
        self,
        settings: Settings,
        *,
        qdrant_client: AsyncQdrantClient | None = None,
        embedder: AsyncDashScopeEmbeddingClient | None = None,
    ) -> None:
        self._settings = settings
        self._collection_name = (settings.qdrant_managed_collection if settings.rule_source_mode == "managed"
                                 else settings.qdrant_collection)
        self._default_min_score = settings.rule_min_score
        self._owns_client = qdrant_client is None
        self._client = qdrant_client if qdrant_client is not None else create_async_qdrant_client(settings)
        self._owns_embedder = embedder is None
        self._embedder = embedder

    async def aclose(self) -> None:
        try:
            if self._owns_embedder and self._embedder is not None:
                await self._embedder.aclose()
        finally:
            if self._owns_client:
                await self._client.close()

    async def search(
        self,
        query: str,
        *,
        top_k: int = 4,
        min_score: float | None = None,
    ) -> list[RuleSearchHit]:
        query = query.strip()
        if not query:
            return []
        if not 1 <= top_k <= 20:
            raise ValueError("top_k 必须在 1 到 20 之间")

        try:
            result = await self.recall_dense(
                query, limit=top_k, min_score=self._default_min_score if min_score is None else min_score,
                embedding_timeout=self._settings.rule_embedding_timeout_seconds,
                qdrant_timeout=self._settings.rule_qdrant_timeout_seconds,
                deadline=perf_counter() + self._settings.rule_retrieval_timeout_seconds,
            )
        except StageError:
            raise RuleSearchUnavailableError() from None
        return [candidate.hit for candidate in result.candidates]

    async def recall_dense(
        self, query: str, *, limit: int, min_score: float | None | object = _UNSET,
        embedding_timeout: float | None = None, qdrant_timeout: float | None = None,
        deadline: float | None = None,
        allowed_point_ids: Sequence[str] | None = None,
    ) -> DenseRecallResult:
        if allowed_point_ids is None and self._settings.rule_source_mode == "managed":
            raise StageError("qdrant", "QDRANT_INVALID_RESPONSE")
        if allowed_point_ids is not None and not allowed_point_ids:
            return DenseRecallResult([], 0, 0)
        threshold = self._default_min_score if min_score is _UNSET else min_score
        start = perf_counter()
        try:
            if self._embedder is None:
                key = self._settings.dashscope_api_key
                if key is None or not key.get_secret_value().strip():
                    raise EmbeddingError("未配置向量服务", "EMBEDDING_NOT_CONFIGURED")
                self._embedder = AsyncDashScopeEmbeddingClient(self._settings)
            timeout = _stage_timeout(embedding_timeout, deadline)
            async with asyncio.timeout(timeout):
                if isinstance(self._embedder, AsyncDashScopeEmbeddingClient):
                    vector = await self._embedder.embed_query(query, timeout_seconds=timeout)
                else:
                    vector = await self._embedder.embed_query(query)
            if not isinstance(vector, list) or not vector or not all(
                type(x) in (float, int) and isfinite(x) for x in vector
            ):
                raise EmbeddingError("向量无效", "EMBEDDING_INVALID_RESPONSE")
        except (EmbeddingError, httpx.HTTPError, TimeoutError) as exc:
            if isinstance(exc, EmbeddingError):
                reason = exc.reason
            elif isinstance(exc, (httpx.TimeoutException, TimeoutError)):
                reason = "EMBEDDING_TIMEOUT"
            else:
                reason = "EMBEDDING_UPSTREAM_ERROR"
            error = StageError("embedding", reason)
            error.embedding_ms = int((perf_counter() - start) * 1000)
            raise error from None

        qdrant_start = perf_counter()
        embedding_ms = int((qdrant_start - start) * 1000)
        try:
            async with asyncio.timeout(_stage_timeout(qdrant_timeout, deadline)):
                response = await self._client.query_points(
                    self._collection_name,
                    query=vector,
                    query_filter=models.Filter(must=[models.HasIdCondition(has_id=list(allowed_point_ids))])
                    if allowed_point_ids is not None else None,
                    limit=limit,
                    score_threshold=threshold,
                    with_payload=True,
                )
            if not isinstance(response.points, list):
                raise ValueError("规则检索结果无效")
            candidates = _format_candidates(response.points)
            if threshold is not None:
                candidates = [c for c in candidates if c.hit["score"] > threshold]
            return DenseRecallResult(candidates, embedding_ms, int((perf_counter() - qdrant_start) * 1000))
        except (
            UnexpectedResponse,
            ResponseHandlingException,
            httpx.HTTPError,
            TimeoutError,
            AssertionError,  # Qdrant 客户端在查询响应缺少 result 时抛出断言
            AttributeError,
            KeyError,
            OverflowError,
            TypeError,
            ValueError,
        ) as exc:
            cause = exc.source if isinstance(exc, ResponseHandlingException) else exc
            if isinstance(cause, (httpx.TimeoutException, TimeoutError)):
                reason = "QDRANT_TIMEOUT"
            elif isinstance(cause, (UnexpectedResponse, httpx.HTTPError)):
                reason = "QDRANT_UPSTREAM_ERROR"
            else:
                reason = "QDRANT_INVALID_RESPONSE"
            error = StageError("qdrant", reason)
            error.embedding_ms = embedding_ms
            error.qdrant_ms = int((perf_counter() - qdrant_start) * 1000)
            raise error from None


def _stage_timeout(limit: float | None, deadline: float | None) -> float | None:
    if deadline is None:
        return limit
    remaining = deadline - perf_counter()
    if remaining <= 0:
        raise TimeoutError
    return remaining if limit is None else min(limit, remaining)
