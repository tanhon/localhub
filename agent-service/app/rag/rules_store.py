from collections.abc import Sequence
from math import ceil
from typing import TypedDict

from qdrant_client import QdrantClient, models

from app.config import Settings

from .chunking import RuleChunk
from .embeddings import EMBEDDING_DIMENSIONS, EmbeddingClient


class RuleSearchHit(TypedDict):
    citationId: str
    title: str
    source: str
    excerpt: str
    text: str
    score: float


class IngestSummary(TypedDict):
    collection: str
    total_chunks: int
    inserted: int
    updated: int
    skipped: int
    deleted: int
    embedded_chunks: int
    embedding_calls: int  # 对 embed_documents 的调用次数。HTTP 分批由嵌入客户端负责。


class CollectionConfigError(ValueError):
    pass


def create_qdrant_client(settings: Settings) -> QdrantClient:
    return QdrantClient(
        url=str(settings.qdrant_url),
        trust_env=False,
        timeout=ceil(settings.request_timeout_seconds),
    )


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

    def ingest(self, chunks: Sequence[RuleChunk], embedder: EmbeddingClient) -> IngestSummary:
        if not chunks:
            raise ValueError("规则切片不能为空，已拒绝执行以保护现有索引")
        current_ids = {chunk.point_id for chunk in chunks}
        if len(current_ids) != len(chunks):
            raise ValueError("规则切片 ID 必须唯一")

        self.ensure_collection()
        existing = self._existing_hashes()
        to_upsert = [chunk for chunk in chunks if existing.get(chunk.point_id) != chunk.content_hash]
        inserted = sum(chunk.point_id not in existing for chunk in to_upsert)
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
            # Qdrant 的数字 ID 需要按整数删除，规则切片则统一使用 UUID。
            stale_points = [int(point_id) if point_id.isdecimal() else point_id for point_id in stale_ids]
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

        points = self._client.query_points(
            self.collection_name,
            query=embedder.embed_query(query),
            limit=top_k,
            score_threshold=min_score,
            with_payload=True,
        ).points
        hits = []
        for point in sorted(points, key=lambda point: point.score, reverse=True):
            payload = point.payload or {}
            text = payload["text"]
            body = text.partition("\n")[2]
            hits.append(RuleSearchHit(
                citationId=str(point.id),
                title=payload["title"],
                source=payload["source"],
                excerpt=" ".join(body.split())[:220],
                text=text,
                score=float(point.score),
            ))
        return hits
