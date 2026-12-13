import httpx

from app.config import Settings
from app.rag.chunking import current_index_profile
from app.rag.rules_store import RuleSearchUnavailableError
from app.rag.snapshot import (
    ManagedRuleSnapshotStore, ManifestEntry, RuleSnapshot, RuleSnapshotPin, SnapshotRequest, by_logical,
)


class ActiveSnapshot(SnapshotRequest):
    initialized: bool
    pointManifest: list[ManifestEntry]


class RuleSnapshotClient:
    def __init__(self, settings: Settings, store: ManagedRuleSnapshotStore, *,
                 transport: httpx.AsyncBaseTransport | None = None):
        self.store = store
        self._profile = current_index_profile(settings.embedding_model)
        self._token = settings.localhub_internal_token
        self._client = httpx.AsyncClient(
            base_url=str(settings.localhub_base_url), timeout=settings.request_timeout_seconds,
            follow_redirects=False, trust_env=False, transport=transport,
        )

    async def aclose(self) -> None:
        await self._client.aclose()

    async def pin_snapshot(self, pin: RuleSnapshotPin) -> RuleSnapshot:
        async with pin.lock:
            if pin.snapshot is not None:
                return pin.snapshot
            async with self.store.refresh_lock:
                try:
                    snapshot = await self._refresh()
                except (httpx.HTTPError, ValueError, RecursionError):
                    raise RuleSearchUnavailableError() from None
                pin.pin_snapshot(self.store, snapshot)
                return snapshot

    async def _refresh(self) -> RuleSnapshot:
        token = self._token.get_secret_value() if self._token else ""
        if not token.strip():
            raise RuleSearchUnavailableError()
        active = self.store.active_snapshot
        headers = {"X-Internal-Token": token}
        if active:
            headers["If-None-Match"] = active.etag
        response = await self._client.get("/api/internal/rule-documents/active-snapshot", headers=headers)
        etag = response.headers.get("ETag")
        if response.status_code == 304 and active and etag in (None, active.etag):
            return active
        if response.status_code != 200:
            raise RuleSearchUnavailableError()
        data = response.json()
        if not isinstance(data, dict) or data.get("initialized") is not True:
            raise RuleSearchUnavailableError()
        request = ActiveSnapshot.model_validate(data)
        known = self.store.check_revision(request.revision, request.snapshotSha256)
        chunks = request.checked_chunks(self._profile)
        entries = by_logical(request.pointManifest)
        if len(entries) != len(chunks):
            raise RuleSearchUnavailableError()
        mapping = {}
        for chunk in chunks:
            entry = entries.get(chunk.point_id)
            if not entry or entry.docId != chunk.doc_id or entry.contentHash != chunk.content_hash:
                raise RuleSearchUnavailableError()
            mapping[entry.physicalPointId] = chunk.point_id

        # 快照哈希不包含物理点清单，晋升候选前还要单独核对映射。
        if known and known.logical_by_physical == mapping:
            snapshot = known
        else:
            snapshot = RuleSnapshot.build(request, chunks, mapping)
        if etag is not None and etag != snapshot.etag:
            raise RuleSearchUnavailableError()
        self.store.activate(snapshot)
        return snapshot
