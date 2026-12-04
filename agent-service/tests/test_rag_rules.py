import asyncio
import json
import os
import subprocess
import sys
import traceback
from collections import Counter
from collections.abc import Iterator, Sequence
from hashlib import sha256
from math import sqrt
from pathlib import Path
from uuid import NAMESPACE_URL, UUID, uuid5

import httpx
import pytest
from qdrant_client import QdrantClient, models

from app.config import SERVICE_DIR, Settings
from app.rag.chunking import DEFAULT_KNOWLEDGE_DIR, INTRO_SECTION_ANCHOR, load_rule_chunks
from app.rag.embeddings import (
    EMBEDDING_DIMENSIONS,
    AsyncDashScopeEmbeddingClient,
    DashScopeEmbeddingClient,
    EmbeddingError,
)
from app.rag.rules_store import CollectionConfigError, RulesVectorStore


EXPECTED_DOCS = {
    "activity-and-notifications",
    "agent-confirmation-and-account",
    "reservation-rules",
    "waitlist-rules",
}


class FakeEmbedder:
    def __init__(self) -> None:
        self.document_calls: list[list[str]] = []
        self.queries: list[str] = []

    @staticmethod
    def vector(text: str) -> list[float]:
        vector = [0.0] * EMBEDDING_DIMENSIONS
        grams = [text[i : i + 2] for i in range(len(text) - 1)] or [text]
        for gram in grams:
            digest = sha256(gram.encode("utf-8")).digest()
            index = int.from_bytes(digest[:2], "big") % EMBEDDING_DIMENSIONS
            vector[index] += 1
        length = sqrt(sum(value * value for value in vector))
        return [value / length for value in vector]

    def embed_documents(self, texts: Sequence[str]) -> list[list[float]]:
        self.document_calls.append(list(texts))
        return [self.vector(text) for text in texts]

    def embed_query(self, text: str) -> list[float]:
        self.queries.append(text)
        return self.vector(text)


@pytest.fixture
def store() -> Iterator[tuple[QdrantClient, RulesVectorStore]]:
    client = QdrantClient(":memory:")
    try:
        yield client, RulesVectorStore(client, "rules")
    finally:
        client.close()


@pytest.fixture
def rules_files(tmp_path: Path) -> tuple[Path, Path]:
    current_doc = tmp_path / "rules.md"
    current_doc.write_text(
        "# 活动规则\n\n## 预约\n\n普通预约条件。\n\n## 候补\n\n候补规则原文。"
        "\n\n## 通知\n\n活动变更通知。\n\n## 过期\n\n候补过期规则。\n",
        encoding="utf-8",
    )
    old_doc = tmp_path / "old-doc.md"
    old_doc.write_text("# 旧规则\n\n## 旧场次\n\n待清除。\n", encoding="utf-8")
    return current_doc, old_doc


def test_curated_corpus_chunks_have_stable_ids_and_public_sources() -> None:
    chunks = load_rule_chunks()

    assert {chunk.doc_id for chunk in chunks} == EXPECTED_DOCS
    assert len({chunk.point_id for chunk in chunks}) == len(chunks)
    assert [chunk.doc_id for chunk in chunks] == sorted(chunk.doc_id for chunk in chunks)
    for chunk in chunks:
        assert chunk.text.startswith(f"{chunk.title}\n")
        assert chunk.text.partition("\n")[2].strip()
        assert chunk.source == f"knowledge/{chunk.doc_id}.md#{chunk.section_anchor}"
        assert UUID(chunk.point_id).version == 5
        point_name = f"localhub:rule:{chunk.doc_id}:{chunk.section_anchor}:{chunk.chunk_index}"
        assert chunk.point_id == str(uuid5(NAMESPACE_URL, point_name))
        content = f"{chunk.title}\n{chunk.source}\n{chunk.text}".encode("utf-8")
        assert chunk.content_hash == sha256(content).hexdigest()


def test_curated_corpus_has_no_internal_terms_or_boilerplate() -> None:
    forbidden_terms = (
        "FOR UPDATE",
        "FOR SHARE",
        "application-secret",
        "Redis Cluster",
        "Outbox",
        "RabbitMQ",
        "/api/admin/",
        "不保证",
        "不承诺",
        "仅供参考",
        "视情况而定",
        "不一定",
    )
    for path in DEFAULT_KNOWLEDGE_DIR.glob("*.md"):
        text = path.read_text(encoding="utf-8").casefold()
        assert not [term for term in forbidden_terms if term.casefold() in text], path.name


@pytest.mark.parametrize(
    ("body", "limit", "parts"),
    [
        ("第一段。\n\n第二段。\n\n第三段。", 10, ["第一段。\n\n第二段。", "第三段。"]),
        ("预约资格。候补条件！结束时间？开放窗口；", 5, ["预约资格。", "候补条件！", "结束时间？", "开放窗口；"]),
        ("First. Second! Third?", 7, ["First.", "Second!", "Third?"]),
        ("前段。\n\n          后段。", 10, ["前段。\n\n后段。"]),
    ],
    ids=["paragraphs", "chinese-sentences", "english-sentences", "indented-paragraph"],
)
def test_long_sections_keep_context_and_split_at_natural_boundaries(
    tmp_path: Path, body: str, limit: int, parts: list[str]
) -> None:
    (tmp_path / "long-doc.md").write_text(f"# 活动规则\n\n### 场次\n\n{body}\n", encoding="utf-8")

    chunks = load_rule_chunks(tmp_path, max_chunk_chars=limit)

    assert [chunk.text for chunk in chunks] == [f"活动规则 / 场次\n{part}" for part in parts]
    assert [chunk.chunk_index for chunk in chunks] == list(range(len(parts)))


def test_intro_between_title_and_first_section_is_chunked(tmp_path: Path) -> None:
    (tmp_path / "intro-doc.md").write_text(
        "# 活动规则\n\n以下规则适用于普通场次。\n\n## 资格\n\n登录后可预约。\n",
        encoding="utf-8",
    )

    chunks = load_rule_chunks(tmp_path)

    assert len(chunks) == 2
    intro, section = chunks
    assert intro.section_anchor == INTRO_SECTION_ANCHOR
    assert intro.chunk_index == 0
    assert intro.title == "活动规则 / 导言"
    assert intro.source == "knowledge/intro-doc.md#活动规则"
    assert intro.text == "活动规则 / 导言\n以下规则适用于普通场次。"
    assert intro.point_id == str(uuid5(NAMESPACE_URL, f"localhub:rule:intro-doc:{INTRO_SECTION_ANCHOR}:0"))
    assert intro.content_hash == sha256(f"{intro.title}\n{intro.source}\n{intro.text}".encode("utf-8")).hexdigest()
    assert section.section_anchor == "资格"


def test_long_intro_splits_with_context_header(tmp_path: Path) -> None:
    (tmp_path / "intro-long.md").write_text(
        "# 活动规则\n\n第一段导言。\n\n第二段导言。\n\n## 资格\n\n正文。\n",
        encoding="utf-8",
    )

    chunks = load_rule_chunks(tmp_path, max_chunk_chars=8)

    intro_chunks = [chunk for chunk in chunks if chunk.section_anchor == INTRO_SECTION_ANCHOR]
    assert [chunk.text for chunk in intro_chunks] == [
        "活动规则 / 导言\n第一段导言。",
        "活动规则 / 导言\n第二段导言。",
    ]
    assert [chunk.chunk_index for chunk in intro_chunks] == [0, 1]


def test_intro_anchor_collision_with_reserved_heading_is_rejected(tmp_path: Path) -> None:
    (tmp_path / "intro-collision.md").write_text(
        f"# 活动规则\n\n这是导言。\n\n## {INTRO_SECTION_ANCHOR}\n\n冲突小节。\n",
        encoding="utf-8",
    )

    with pytest.raises(ValueError, match="小节锚点为空或重复"):
        load_rule_chunks(tmp_path)


@pytest.mark.parametrize(
    ("filename", "text"),
    [
        ("rules.md", "# 规则\n\n## 场次\n\n第一段。\n\n### 场次\n\n第二段。"),
        ("rules.md", "## 场次\n\n第一段。"),
        ("rules.md", "# 规则\n\n只有标题正文。"),
        ("rules.md", "# 规则\n\n## 场次\n\n第一段。\n\n## 空章节"),
        ("Invalid.md", "# 规则\n\n## 场次\n\n正文。"),
    ],
    ids=["duplicate-anchor", "missing-title", "missing-section", "empty-section", "invalid-slug"],
)
def test_invalid_markdown_is_rejected(tmp_path: Path, filename: str, text: str) -> None:
    (tmp_path / filename).write_text(text, encoding="utf-8")
    with pytest.raises(ValueError):
        load_rule_chunks(tmp_path)


def test_directory_requires_markdown_files(tmp_path: Path) -> None:
    with pytest.raises(ValueError):
        load_rule_chunks(tmp_path / "missing")
    with pytest.raises(ValueError):
        load_rule_chunks(tmp_path)
    (tmp_path / "readme.txt").write_text("ignored", encoding="utf-8")
    with pytest.raises(ValueError):
        load_rule_chunks(tmp_path)


def test_ingest_twice_skips_every_unchanged_uuid(store: tuple[QdrantClient, RulesVectorStore]) -> None:
    client, rules = store
    chunks = load_rule_chunks()
    embedder = FakeEmbedder()
    count = len(chunks)

    assert rules.ingest(chunks, embedder) == {
        "collection": "rules",
        "total_chunks": count,
        "inserted": count,
        "updated": 0,
        "skipped": 0,
        "deleted": 0,
        "embedded_chunks": count,
        "embedding_calls": 1,
    }
    assert rules.ingest(chunks, embedder) == {
        "collection": "rules",
        "total_chunks": count,
        "inserted": 0,
        "updated": 0,
        "skipped": count,
        "deleted": 0,
        "embedded_chunks": 0,
        "embedding_calls": 0,
    }
    assert embedder.document_calls == [[chunk.text for chunk in chunks]]
    assert client.count("rules", exact=True).count == count


def test_ingest_updates_in_place_and_removes_stale_points(
    store: tuple[QdrantClient, RulesVectorStore], rules_files: tuple[Path, Path]
) -> None:
    client, rules = store
    current_doc, old_doc = rules_files
    original = load_rule_chunks(current_doc.parent)
    embedder = FakeEmbedder()
    rules.ingest(original, embedder)

    old_doc.unlink()
    edited_markdown = current_doc.read_text(encoding="utf-8").replace("候补规则原文。", "候补规则已更新。")
    current_doc.write_text(edited_markdown.split("\n\n## 过期")[0], encoding="utf-8")
    edited = load_rule_chunks(current_doc.parent)
    updated_chunk = next(chunk for chunk in edited if chunk.section_anchor == "候补")
    previous_chunk = next(chunk for chunk in original if chunk.section_anchor == "候补")

    summary = rules.ingest(edited, embedder)

    assert updated_chunk.point_id == previous_chunk.point_id
    assert updated_chunk.content_hash != previous_chunk.content_hash
    assert summary == {
        "collection": "rules",
        "total_chunks": 3,
        "inserted": 0,
        "updated": 1,
        "skipped": 2,
        "deleted": 2,
        "embedded_chunks": 1,
        "embedding_calls": 1,
    }
    assert embedder.document_calls[-1] == [updated_chunk.text]
    points, _ = client.scroll("rules")
    payloads = {point.id: point.payload for point in points}
    assert set(payloads) == {chunk.point_id for chunk in edited}
    assert payloads[updated_chunk.point_id] == {
        "doc_id": updated_chunk.doc_id,
        "section_anchor": updated_chunk.section_anchor,
        "chunk_index": updated_chunk.chunk_index,
        "content_hash": updated_chunk.content_hash,
        "title": updated_chunk.title,
        "source": updated_chunk.source,
        "text": updated_chunk.text,
    }


def test_ingest_finds_points_past_the_first_scroll_page(
    store: tuple[QdrantClient, RulesVectorStore], tmp_path: Path
) -> None:
    client, rules = store
    sections = [f"## 规则{i}\n\n正文{i}。" for i in range(101)]
    (tmp_path / "many-rules.md").write_text("\n\n".join(["# 活动规则", *sections]), encoding="utf-8")
    chunks = load_rule_chunks(tmp_path)
    embedder = FakeEmbedder()
    rules.ingest(chunks, embedder)
    retained = max(chunks, key=lambda chunk: chunk.point_id)

    summary = rules.ingest([retained], embedder)

    assert (summary["skipped"], summary["deleted"], summary["embedding_calls"]) == (1, 100, 0)
    points, _ = client.scroll("rules")
    assert [point.id for point in points] == [retained.point_id]


def test_embedding_failure_and_empty_input_preserve_all_existing_points(
    store: tuple[QdrantClient, RulesVectorStore], rules_files: tuple[Path, Path]
) -> None:
    client, rules = store
    current_doc, old_doc = rules_files
    rules.ingest(load_rule_chunks(current_doc.parent), FakeEmbedder())
    before = client.scroll("rules", with_vectors=True)
    old_doc.unlink()
    edited_markdown = current_doc.read_text(encoding="utf-8").replace("条件。", "要求。")
    current_doc.write_text(edited_markdown.replace("原文。", "已更新。"), encoding="utf-8")

    class FailingEmbedder(FakeEmbedder):
        def embed_documents(self, texts: Sequence[str]) -> list[list[float]]:
            assert len(texts) == 2
            self.vector(texts[0])
            raise EmbeddingError("mock batch failure")

    with pytest.raises(EmbeddingError, match="mock batch failure"):
        rules.ingest(load_rule_chunks(current_doc.parent), FailingEmbedder())
    assert client.scroll("rules", with_vectors=True) == before

    with pytest.raises(ValueError, match="规则切片不能为空"):
        rules.ingest([], FakeEmbedder())
    assert client.scroll("rules", with_vectors=True) == before


def test_unconfirmed_upsert_preserves_stale_points(
    store: tuple[QdrantClient, RulesVectorStore], rules_files: tuple[Path, Path], monkeypatch: pytest.MonkeyPatch
) -> None:
    client, rules = store
    current_doc, old_doc = rules_files
    embedder = FakeEmbedder()
    rules.ingest(load_rule_chunks(current_doc.parent), embedder)
    before = client.scroll("rules", with_vectors=True)
    old_doc.unlink()
    current_doc.write_text(
        current_doc.read_text(encoding="utf-8").replace("原文。", "已更新。"), encoding="utf-8"
    )

    def acknowledge_upsert(*args: object, **kwargs: object) -> models.UpdateResult:
        assert kwargs["wait"] is True
        return models.UpdateResult(status=models.UpdateStatus.ACKNOWLEDGED)

    monkeypatch.setattr(client, "upsert", acknowledge_upsert)
    with pytest.raises(RuntimeError, match="未确认规则切片写入完成"):
        rules.ingest(load_rule_chunks(current_doc.parent), embedder)
    assert client.scroll("rules", with_vectors=True) == before


@pytest.mark.parametrize(
    "vectors_config",
    [
        models.VectorParams(size=1536, distance=models.Distance.COSINE),
        models.VectorParams(size=EMBEDDING_DIMENSIONS, distance=models.Distance.EUCLID),
        {"rule": models.VectorParams(size=EMBEDDING_DIMENSIONS, distance=models.Distance.COSINE)},
    ],
    ids=["wrong-size", "wrong-distance", "named-vectors"],
)
def test_existing_collection_must_match_without_overwrite(
    store: tuple[QdrantClient, RulesVectorStore],
    vectors_config: models.VectorParams | dict[str, models.VectorParams],
) -> None:
    client, rules = store
    client.create_collection("rules", vectors_config=vectors_config)

    with pytest.raises(CollectionConfigError, match="rules"):
        rules.ensure_collection()

    assert client.get_collection("rules").config.params.vectors == vectors_config


def test_search_ranks_hits_and_applies_limits(
    store: tuple[QdrantClient, RulesVectorStore], rules_files: tuple[Path, Path]
) -> None:
    _, rules = store
    chunks = load_rule_chunks(rules_files[0].parent)
    target = next(chunk for chunk in chunks if chunk.section_anchor == "候补")
    embedder = FakeEmbedder()
    rules.ingest(chunks, embedder)

    hits = rules.search(f" {target.text} ", embedder, top_k=3)

    assert len(hits) == 3
    assert [hit["score"] for hit in hits] == sorted((hit["score"] for hit in hits), reverse=True)
    assert hits[0] == {
        "citationId": target.point_id,
        "title": target.title,
        "source": target.source,
        "excerpt": "候补规则原文。",
        "text": target.text,
        "score": pytest.approx(1.0),
    }
    assert embedder.queries == [target.text]
    assert rules.search(target.text, embedder, top_k=1) == hits[:1]
    threshold = (hits[0]["score"] + hits[1]["score"]) / 2
    assert rules.search(target.text, embedder, min_score=threshold) == hits[:1]
    queries = embedder.queries.copy()
    assert rules.search(" \n\t ", embedder) == []
    for invalid_top_k in (0, 21):
        with pytest.raises(ValueError):
            rules.search(target.text, embedder, top_k=invalid_top_k)
    assert embedder.queries == queries


@pytest.fixture
def embedding_settings() -> Settings:
    return Settings(
        _env_file=None,
        dashscope_base_url="https://dashscope.test/compatible-mode/v1",
        dashscope_api_key="unit-test-dashscope-key",
        embedding_model="text-embedding-v4",
        llm_timeout_seconds=7.5,
    )


def test_dashscope_batches_inputs_and_reorders_vectors(embedding_settings: Settings) -> None:
    batches: list[list[str]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content)
        inputs = body["input"]
        assert request.method == "POST"
        assert request.url.path == "/compatible-mode/v1/embeddings"
        assert request.headers["Authorization"] == "Bearer unit-test-dashscope-key"
        assert request.extensions["timeout"]["read"] == 7.5
        assert body == {
            "model": "text-embedding-v4",
            "input": inputs,
            "dimensions": EMBEDDING_DIMENSIONS,
            "encoding_format": "float",
        }
        batches.append(inputs)
        data = [
            {"index": i, "embedding": [int(text)] + [0.0] * (EMBEDDING_DIMENSIONS - 1)}
            for i, text in reversed(list(enumerate(inputs)))
        ]
        return httpx.Response(200, json={"data": data})

    texts = [str(i) for i in range(23)]
    with DashScopeEmbeddingClient(embedding_settings, transport=httpx.MockTransport(handler)) as embedder:
        vectors = embedder.embed_documents(texts)

    assert batches == [texts[:10], texts[10:20], texts[20:]]
    assert [vec[0] for vec in vectors] == list(range(23))
    assert all(len(vec) == EMBEDDING_DIMENSIONS for vec in vectors)


@pytest.mark.parametrize(
    "vector",
    [
        [1.0],
        [float("nan")] + [0.0] * (EMBEDDING_DIMENSIONS - 1),
        [float("inf")] + [0.0] * (EMBEDDING_DIMENSIONS - 1),
        [True] + [0.0] * (EMBEDDING_DIMENSIONS - 1),
        ["1.0"] + [0.0] * (EMBEDDING_DIMENSIONS - 1),
    ],
    ids=["wrong-dimension", "nan", "infinity", "boolean", "string"],
)
def test_dashscope_rejects_invalid_vectors(embedding_settings: Settings, vector: list[object]) -> None:
    payload = {"data": [{"index": 0, "embedding": vector}]}
    transport = httpx.MockTransport(lambda _: httpx.Response(200, content=json.dumps(payload)))

    with DashScopeEmbeddingClient(embedding_settings, transport=transport) as embedder:
        with pytest.raises(EmbeddingError):
            embedder.embed_query("预约")


@pytest.mark.parametrize("indices", [[], [0], [0, 0], [0, 2]], ids=["empty", "too-few", "duplicate", "out-of-range"])
def test_dashscope_rejects_invalid_indices_or_vector_count(embedding_settings: Settings, indices: list[int]) -> None:
    data = [{"index": index, "embedding": [1.0] * EMBEDDING_DIMENSIONS} for index in indices]
    transport = httpx.MockTransport(lambda _: httpx.Response(200, json={"data": data}))

    with DashScopeEmbeddingClient(embedding_settings, transport=transport) as embedder:
        with pytest.raises(EmbeddingError):
            embedder.embed_documents(["预约", "候补"])


@pytest.mark.parametrize("outcome", [401, 500, "timeout", "network", "invalid-json"])
def test_dashscope_errors_keep_secrets_and_upstream_body_private(
    embedding_settings: Settings, outcome: int | str
) -> None:
    api_key = "unit-test-dashscope-key"
    upstream_body = f"raw upstream body with {api_key}"

    def handler(request: httpx.Request) -> httpx.Response:
        if outcome == "timeout":
            raise httpx.ReadTimeout(upstream_body, request=request)
        if outcome == "network":
            raise httpx.ConnectError(upstream_body, request=request)
        if outcome == "invalid-json":
            return httpx.Response(200, text=upstream_body)
        assert isinstance(outcome, int)
        return httpx.Response(outcome, text=upstream_body)

    with DashScopeEmbeddingClient(embedding_settings, transport=httpx.MockTransport(handler)) as embedder:
        with pytest.raises(EmbeddingError) as raised:
            embedder.embed_query("预约")

    formatted = "".join(traceback.format_exception(raised.value))
    assert api_key not in formatted
    assert upstream_body not in formatted
    if isinstance(outcome, int):
        assert str(outcome) in str(raised.value)


def test_async_dashscope_uses_mock_transport(embedding_settings: Settings) -> None:
    expected = [1.0] * EMBEDDING_DIMENSIONS

    async def handler(request: httpx.Request) -> httpx.Response:
        assert json.loads(request.content)["input"] == ["候补"]
        return httpx.Response(200, json={"data": [{"index": 0, "embedding": expected}]})

    async def check_query() -> None:
        async with AsyncDashScopeEmbeddingClient(
            embedding_settings, transport=httpx.MockTransport(handler)
        ) as embedder:
            assert await embedder.embed_query("候补") == expected

    asyncio.run(check_query())


def test_ingestion_cli_dry_run() -> None:
    result = subprocess.run(
        [sys.executable, "scripts/ingest_rules.py", "--dry-run"],
        cwd=SERVICE_DIR,
        env={**os.environ, "PYTHONIOENCODING": "utf-8"},
        capture_output=True,
        encoding="utf-8",
        timeout=15,
    )

    assert result.returncode == 0, result.stderr
    counts = Counter(chunk.doc_id for chunk in load_rule_chunks())
    assert f"documents={len(counts)}, chunks={sum(counts.values())}" in result.stdout
    for doc_id, count in counts.items():
        assert f"{doc_id}: chunks={count}" in result.stdout
        assert f"knowledge/{doc_id}.md#" in result.stdout
