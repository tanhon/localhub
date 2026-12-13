import asyncio
from itertools import batched
from uuid import NAMESPACE_URL, uuid5

from pydantic import Field
from qdrant_client import AsyncQdrantClient

from app.config import Settings

from .chunking import RuleChunk, content_sha256, current_index_profile, parse_markdown
from .embeddings import EMBEDDING_BATCH_SIZE, AsyncDashScopeEmbeddingClient
from .rules_store import ManagedRulesVectorStore, create_async_qdrant_client
from .snapshot import (
    ManagedRuleSnapshotStore, ManifestEntry, PointId, PreviewRequest, RuleRequest, RuleRequestError,
    RuleSnapshot, SnapshotRequest, by_logical,
)


class SyncRequest(SnapshotRequest):
    baseRevision: int = Field(ge=0)
    basePointManifest: list[ManifestEntry]


class GCRequest(RuleRequest):
    activeRevision: int = Field(ge=0)
    protectedPhysicalPointIds: list[PointId]


def physical_point_id(revision: int, profile: str, chunk: RuleChunk) -> str:
    name = f"localhub:rule-point:{revision}:{profile}:{chunk.point_id}:{chunk.content_hash}"
    return str(uuid5(NAMESPACE_URL, name))


def _matches(payload: dict, chunk: RuleChunk, profile: str) -> bool:
    return (payload.get("logical_point_id") == chunk.point_id
            and payload.get("content_hash") == chunk.content_hash
            and payload.get("index_profile") == profile)


class RuleSyncCoordinator:
    def __init__(self, settings: Settings, store: ManagedRuleSnapshotStore, *,
                 qdrant_client: AsyncQdrantClient | None = None,
                 embedder: AsyncDashScopeEmbeddingClient | None = None):
        self.settings = settings
        self.store = store
        self.profile = current_index_profile(settings.embedding_model)
        self._write_lock = asyncio.Lock()
        self._owns_client = qdrant_client is None
        self._owns_embedder = embedder is None
        self._embedder = embedder
        self.vectors = ManagedRulesVectorStore(
            qdrant_client if qdrant_client is not None else create_async_qdrant_client(settings),
            settings.qdrant_managed_collection,
        )

    async def aclose(self) -> None:
        try:
            if self._owns_embedder and self._embedder is not None:
                await self._embedder.aclose()
        finally:
            if self._owns_client:
                await self.vectors.client.close()

    def preview(self, request: PreviewRequest) -> dict:
        title, chunks = parse_markdown(request.docId, request.markdown)
        return {
            "docId": request.docId, "title": title, "contentSha256": content_sha256(request.markdown),
            "chunkCount": len(chunks), "indexProfile": self.profile,
            "chunks": [
                dict(logicalPointId=c.point_id, sectionAnchor=c.section_anchor, chunkIndex=c.chunk_index,
                     title=c.title, source=c.source, contentHash=c.content_hash)
                for c in chunks
            ],
        }

    async def sync_prepare(self, request: SyncRequest) -> dict:
        async with asyncio.timeout(self.settings.rule_sync_timeout_seconds) as timeout, self._write_lock:
            known = self.store.check_revision(request.revision, request.snapshotSha256)
            chunks = request.checked_chunks(self.profile)
            base = by_logical(request.basePointManifest)
            await self.vectors.ensure_collection()
            # 同时核对基线和本次可能已经写入的点，不能仅凭 Java 清单判断向量存在。
            generated = {c.point_id: physical_point_id(request.revision, self.profile, c) for c in chunks}
            old_ids = {entry.physicalPointId for entry in base.values()}
            payloads = await self.vectors.payloads(sorted(old_ids.union(generated.values())))
            missing = []
            mapping = {}
            manifest = []
            replay = known is not None
            for chunk in chunks:
                logical = chunk.point_id
                previous = base.get(logical)
                if (previous and previous.contentHash == chunk.content_hash and previous.docId == chunk.doc_id
                        and _matches(payloads.get(previous.physicalPointId, {}), chunk, self.profile)):
                    pid = previous.physicalPointId
                else:
                    pid = generated[logical]
                    if pid not in payloads:
                        missing.append((pid, chunk))
                    elif _matches(payloads[pid], chunk, self.profile):
                        replay = True
                    else:
                        raise RuleRequestError(409, "REVISION_HASH_CONFLICT", "物理点已存在且内容不匹配")
                mapping[pid] = logical
                manifest.append(dict(logicalPointId=logical, physicalPointId=pid,
                                     contentHash=chunk.content_hash, docId=chunk.doc_id))

            batches = 0
            for batch in batched(missing, EMBEDDING_BATCH_SIZE):
                if self._embedder is None:
                    self._embedder = AsyncDashScopeEmbeddingClient(self.settings)
                vectors = await self._embedder.embed_documents([chunk.text for _, chunk in batch])
                batches += 1
                await self.vectors.upsert(batch, vectors, self.profile)

            candidate = RuleSnapshot.build(request, chunks, mapping)
            # 本地 BM25 构建期间没有 await，切换候选前也要检查总预算。
            if asyncio.get_running_loop().time() >= timeout.when():
                raise TimeoutError
            self.store.prepare(candidate)
            return {
                "revision": request.revision, "snapshotSha256": request.snapshotSha256, "indexProfile": self.profile,
                "status": "PREPARED", "idempotentReplay": replay, "pointManifest": manifest,
                "summary": dict(
                    totalDocuments=len(request.documents), totalChunks=len(chunks), reusedChunks=len(chunks) - len(missing),
                    embeddedChunks=len(missing), embeddingHttpBatches=batches, newPoints=len(missing),
                    retiredPoints=len(old_ids.difference(mapping)),
                ),
            }

    async def gc(self, request: GCRequest) -> dict:
        async with asyncio.timeout(self.settings.rule_sync_timeout_seconds), self._write_lock, self.store.refresh_lock:
            active = self.store.active_snapshot
            if active and request.activeRevision < active.revision:
                raise RuleRequestError(409, "STALE_REVISION", "清理请求版本已过期")
            protected_request = set(request.protectedPhysicalPointIds)
            self.store.prune_retired_for_gc(request.activeRevision, protected_request)
            protected = self.store.protected_point_ids().union(protected_request)
            await self.vectors.ensure_collection()
            deleted = await self.vectors.delete_unprotected(protected)
            return {"deletedPoints": deleted, "protectedPoints": len(protected)}
