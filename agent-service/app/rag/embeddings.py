from collections.abc import Iterator, Sequence
from math import isfinite
from typing import Protocol, Self

import httpx

from app.config import Settings


EMBEDDING_DIMENSIONS = 1024
EMBEDDING_BATCH_SIZE = 10


class EmbeddingError(RuntimeError):
    """A safe error from the embedding service."""


class EmbeddingClient(Protocol):
    def embed_documents(self, texts: Sequence[str]) -> list[list[float]]: ...

    def embed_query(self, text: str) -> list[float]: ...


class _DashScopeEndpoint:
    def __init__(self, settings: Settings) -> None:
        if settings.dashscope_base_url is None or not settings.dashscope_api_key:
            raise EmbeddingError("Configure DASHSCOPE_BASE_URL and DASHSCOPE_API_KEY first")
        self._url = f"{str(settings.dashscope_base_url).rstrip('/')}/embeddings"
        self._model = settings.embedding_model
        self._api_key = settings.dashscope_api_key
        self._timeout = settings.llm_timeout_seconds

    def build_request(
        self, client: httpx.Client | httpx.AsyncClient, batch: list[str]
    ) -> httpx.Request:
        return client.build_request(
            "POST",
            self._url,
            headers={"Authorization": f"Bearer {self._api_key.get_secret_value()}"},
            timeout=self._timeout,
            json={
                "model": self._model,
                "input": batch,
                "dimensions": EMBEDDING_DIMENSIONS,
                "encoding_format": "float",
            },
        )


def _batches(texts: Sequence[str]) -> Iterator[list[str]]:
    for start in range(0, len(texts), EMBEDDING_BATCH_SIZE):
        yield list(texts[start : start + EMBEDDING_BATCH_SIZE])


def _read_embeddings(response: httpx.Response, expected_count: int) -> list[list[float]]:
    if not response.is_success:
        raise EmbeddingError(f"DashScope embedding request failed (HTTP {response.status_code})")

    try:
        data = response.json()["data"]
        if not isinstance(data, list) or len(data) != expected_count:
            raise ValueError

        vectors = []
        for index, item in enumerate(sorted(data, key=lambda item: item["index"])):
            if type(item["index"]) is not int or item["index"] != index:
                raise ValueError
            values = item["embedding"]
            if not isinstance(values, list) or len(values) != EMBEDDING_DIMENSIONS:
                raise ValueError
            if any(type(value) not in (int, float) for value in values):
                raise ValueError
            vector = [float(value) for value in values]
            if not all(map(isfinite, vector)):
                raise ValueError
            vectors.append(vector)
        return vectors
    except (KeyError, TypeError, ValueError, OverflowError):
        raise EmbeddingError(f"Invalid DashScope embedding response (HTTP {response.status_code})") from None


class DashScopeEmbeddingClient:
    """Synchronous embeddings for ingestion and command-line search."""

    def __init__(
        self,
        settings: Settings,
        *,
        client: httpx.Client | None = None,
        transport: httpx.BaseTransport | None = None,
    ) -> None:
        if client is not None and transport is not None:
            raise ValueError("Pass either client or transport")
        self._endpoint = _DashScopeEndpoint(settings)
        self._owns_client = client is None
        self._client = client if client is not None else httpx.Client(transport=transport)

    def __enter__(self) -> Self:
        return self

    def __exit__(self, *exc_info: object) -> None:
        self.close()

    def close(self) -> None:
        if self._owns_client:
            self._client.close()

    def embed_documents(self, texts: Sequence[str]) -> list[list[float]]:
        vectors = []
        for batch in _batches(texts):
            try:
                response = self._client.send(self._endpoint.build_request(self._client, batch))
            except httpx.TimeoutException:
                raise EmbeddingError("DashScope embedding request timed out") from None
            except httpx.RequestError:
                raise EmbeddingError("DashScope embedding request failed") from None
            vectors.extend(_read_embeddings(response, len(batch)))
        return vectors

    def embed_query(self, text: str) -> list[float]:
        return self.embed_documents([text])[0]


class AsyncDashScopeEmbeddingClient:
    """Asynchronous embeddings for use by Agent tools."""

    def __init__(
        self,
        settings: Settings,
        *,
        client: httpx.AsyncClient | None = None,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        if client is not None and transport is not None:
            raise ValueError("Pass either client or transport")
        self._endpoint = _DashScopeEndpoint(settings)
        self._owns_client = client is None
        self._client = client if client is not None else httpx.AsyncClient(transport=transport)

    async def __aenter__(self) -> Self:
        return self

    async def __aexit__(self, *exc_info: object) -> None:
        await self.aclose()

    async def aclose(self) -> None:
        if self._owns_client:
            await self._client.aclose()

    async def embed_documents(self, texts: Sequence[str]) -> list[list[float]]:
        vectors = []
        for batch in _batches(texts):
            try:
                response = await self._client.send(self._endpoint.build_request(self._client, batch))
            except httpx.TimeoutException:
                raise EmbeddingError("DashScope embedding request timed out") from None
            except httpx.RequestError:
                raise EmbeddingError("DashScope embedding request failed") from None
            vectors.extend(_read_embeddings(response, len(batch)))
        return vectors

    async def embed_query(self, text: str) -> list[float]:
        return (await self.embed_documents([text]))[0]
