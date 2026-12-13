import asyncio
from collections import Counter
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field
from types import MappingProxyType
from typing import Annotated

from pydantic import BaseModel, ConfigDict, Field

from .bm25 import LocalBM25Index
from .chunking import RuleChunk, RuleSizeError, chunk_markdown, compute_snapshot_sha256, content_sha256


class RuleRequestError(ValueError):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status = status
        self.code = code


class RuleRequest(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid", hide_input_in_errors=True)


class PreviewRequest(RuleRequest):
    docId: str
    markdown: str


class RuleDocument(PreviewRequest):
    versionNo: int = Field(gt=0)
    contentSha256: str


PointId = Annotated[str, Field(pattern=r"^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$")]


class ManifestEntry(RuleRequest):
    logicalPointId: PointId
    physicalPointId: PointId
    contentHash: str
    docId: str


def by_logical(entries: Sequence[ManifestEntry]) -> dict[str, ManifestEntry]:
    result = {entry.logicalPointId: entry for entry in entries}
    if len(result) != len(entries) or len({e.physicalPointId for e in entries}) != len(entries):
        raise RuleRequestError(422, "INVALID_POINT_MANIFEST", "清单中存在重复的切片或物理点")
    return result


class SnapshotRequest(RuleRequest):
    revision: int = Field(gt=0)
    snapshotSha256: str
    indexProfile: str
    documents: list[RuleDocument]

    def checked_chunks(self, profile: str) -> list[RuleChunk]:
        if self.indexProfile != profile:
            raise RuleRequestError(422, "INDEX_PROFILE_MISMATCH", "索引配置不匹配")
        if not self.documents or len({d.docId for d in self.documents}) != len(self.documents):
            raise RuleRequestError(422, "INVALID_RULE_DOCUMENTS", "快照文档不能为空或重复")
        if len(self.documents) > 32 or sum(len(d.markdown.encode()) for d in self.documents) > 1048576:
            raise RuleSizeError("快照不能超过 32 篇或 1 MiB")
        chunks = []
        entries = []
        for doc in sorted(self.documents, key=lambda d: d.docId):
            chunks.extend(chunk_markdown(doc.docId, doc.markdown))
            if len(chunks) > 512:
                raise RuleSizeError("快照不能超过 512 块")
            digest = content_sha256(doc.markdown)
            if digest != doc.contentSha256:
                raise RuleRequestError(422, "SNAPSHOT_HASH_MISMATCH", "文档内容哈希不匹配")
            entries.append(dict(docId=doc.docId, versionNo=doc.versionNo, contentSha256=digest))
        if compute_snapshot_sha256(profile, entries) != self.snapshotSha256:
            raise RuleRequestError(422, "SNAPSHOT_HASH_MISMATCH", "快照哈希不匹配")
        return chunks


@dataclass(frozen=True, slots=True)
class RuleSnapshot:
    revision: int
    snapshot_sha256: str
    index_profile: str
    bm25: LocalBM25Index
    physical_point_ids: tuple[str, ...]
    logical_by_physical: Mapping[str, str]
    chunks_by_logical: Mapping[str, RuleChunk]

    @property
    def etag(self) -> str:
        return f'"rev-{self.revision}-{self.snapshot_sha256}"'

    @classmethod
    def build(cls, request: SnapshotRequest, chunks: Sequence[RuleChunk],
              logical_by_physical: dict[str, str]) -> "RuleSnapshot":
        index = LocalBM25Index.from_chunks(chunks)
        return cls(request.revision, request.snapshotSha256, request.indexProfile, index,
                   tuple(logical_by_physical), MappingProxyType(logical_by_physical.copy()),
                   index.chunks_by_id)


class ManagedRuleSnapshotStore:
    """所有状态切换在同一事件循环中完成，切换和引用计数之间不挂起。"""

    def __init__(self) -> None:
        self.active_snapshot: RuleSnapshot | None = None
        self.candidates_by_revision: dict[int, RuleSnapshot] = {}
        self._pins: Counter[str] = Counter()
        self.refresh_lock = asyncio.Lock()

    def check_revision(self, revision: int, digest: str) -> RuleSnapshot | None:
        active = self.active_snapshot
        if active and revision < active.revision:
            raise RuleRequestError(409, "STALE_REVISION", "快照版本已过期")
        known = active if active and revision == active.revision else self.candidates_by_revision.get(revision)
        if known and known.snapshot_sha256 != digest:
            raise RuleRequestError(409, "REVISION_HASH_CONFLICT", "同一版本的快照哈希冲突")
        return known

    def prepare(self, snapshot: RuleSnapshot) -> None:
        self.check_revision(snapshot.revision, snapshot.snapshot_sha256)
        if not self.active_snapshot or snapshot.revision > self.active_snapshot.revision:
            self.candidates_by_revision[snapshot.revision] = snapshot

    def activate(self, snapshot: RuleSnapshot) -> None:
        self.check_revision(snapshot.revision, snapshot.snapshot_sha256)
        self.active_snapshot = snapshot
        self.candidates_by_revision = {
            r: s for r, s in self.candidates_by_revision.items() if r > snapshot.revision
        }

    def prune_retired_for_gc(self, active_revision: int, protected_ids: set[str]) -> None:
        """Java TX2 已提交 active_revision 后调用 GC，清理已淘汰候选并晋升匹配候选，仍保留活跃轮次引用。"""
        candidate = self.candidates_by_revision.get(active_revision)
        if candidate and set(candidate.physical_point_ids) == protected_ids:
            self.activate(candidate)
            return
        self.candidates_by_revision = {
            r: s for r, s in self.candidates_by_revision.items() if r >= active_revision
        }
        if protected_ids and self.active_snapshot and self.active_snapshot.revision < active_revision:
            self.active_snapshot = None

    def protected_point_ids(self) -> set[str]:
        ids = set(self._pins)
        if self.active_snapshot:
            ids.update(self.active_snapshot.physical_point_ids)
        for snapshot in self.candidates_by_revision.values():
            ids.update(snapshot.physical_point_ids)
        return ids

    def pin_snapshot(self, snapshot: RuleSnapshot) -> None:
        self._pins.update(snapshot.physical_point_ids)

    def release(self, snapshot: RuleSnapshot) -> None:
        for pid in snapshot.physical_point_ids:
            self._pins[pid] -= 1
            if self._pins[pid] == 0:
                del self._pins[pid]


@dataclass
class RuleSnapshotPin:
    """只存在于单轮运行上下文，不能写入图检查点。"""

    snapshot: RuleSnapshot | None = None
    store: ManagedRuleSnapshotStore | None = None
    lock: asyncio.Lock = field(default_factory=asyncio.Lock)

    def pin_snapshot(self, store: ManagedRuleSnapshotStore, snapshot: RuleSnapshot) -> None:
        store.pin_snapshot(snapshot)
        self.store, self.snapshot = store, snapshot

    def release(self) -> None:
        if self.store and self.snapshot:
            self.store.release(self.snapshot)
            self.snapshot = self.store = None
