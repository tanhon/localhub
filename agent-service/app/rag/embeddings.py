import asyncio
from collections.abc import Iterator, Sequence
from math import isfinite
from typing import Protocol, Self

import httpx

from app.config import Settings


EMBEDDING_DIMENSIONS = 1024
EMBEDDING_BATCH_SIZE = 10


class EmbeddingError(RuntimeError):
    """嵌入服务出现安全错误"""

    def __init__(self, message: str, reason: str = "EMBEDDING_UPSTREAM_ERROR") -> None:
        super().__init__(message)
        self.reason = reason


class EmbeddingClient(Protocol):
    def embed_documents(self, texts: Sequence[str]) -> list[list[float]]: ...

    def embed_query(self, text: str) -> list[float]: ...


# 拼装 HTTP 请求的工具类
class _DashScopeEndpoint:
    def __init__(self, settings: Settings) -> None:
        if settings.dashscope_base_url is None or not settings.dashscope_api_key:
            raise EmbeddingError("请先配置 DASHSCOPE_BASE_URL 和 DASHSCOPE_API_KEY", "EMBEDDING_NOT_CONFIGURED")
        self._url = f"{str(settings.dashscope_base_url).rstrip('/')}/embeddings"
        self._model = settings.embedding_model
        self._api_key = settings.dashscope_api_key
        self._timeout = settings.llm_timeout_seconds

    def build_request(
        self, client: httpx.Client | httpx.AsyncClient, batch: list[str], timeout_seconds: float | None = None,
    ) -> httpx.Request:
        return client.build_request(
            "POST",
            self._url,
            headers={"Authorization": f"Bearer {self._api_key.get_secret_value()}"},
            timeout=self._timeout if timeout_seconds is None else timeout_seconds,
            json={
                "model": self._model,
                "input": batch,
                "dimensions": EMBEDDING_DIMENSIONS,
                "encoding_format": "float",
            },
        )

# 把长列表按每 10 条切成一批
def _batches(texts: Sequence[str]) -> Iterator[list[str]]:
    for start in range(0, len(texts), EMBEDDING_BATCH_SIZE):
        yield list(texts[start : start + EMBEDDING_BATCH_SIZE])

# 响应体检查
def _read_embeddings(response: httpx.Response, expected_count: int) -> list[list[float]]:
    if not response.is_success:
        reason = {
            401: "EMBEDDING_AUTH_ERROR", 403: "EMBEDDING_AUTH_ERROR", 429: "EMBEDDING_RATE_LIMITED",
        }.get(response.status_code, "EMBEDDING_UPSTREAM_ERROR")
        raise EmbeddingError(f"百炼向量接口请求失败（HTTP {response.status_code}）", reason)
   
    try:
        data = response.json()["data"]
        if not isinstance(data, list) or len(data) != expected_count:
            raise ValueError # 校验本批发送条数

        vectors = []
        for index, item in enumerate(sorted(data, key=lambda item: item["index"])):
            if type(item["index"]) is not int or item["index"] != index:
                raise ValueError # 校验下标顺序
            
            values = item["embedding"]
            if not isinstance(values, list) or len(values) != EMBEDDING_DIMENSIONS:
                raise ValueError # 校验 1024 维
            
            if any(type(value) not in (int, float) for value in values):
                raise ValueError # 校验向量值的类型
            
            vector = [float(value) for value in values]
            if not all(map(isfinite, vector)):
                raise ValueError # 校验向量值非 NaN
            
            vectors.append(vector)
        return vectors
    except (KeyError, TypeError, ValueError, OverflowError):
        raise EmbeddingError(
            f"百炼向量接口响应格式无效（HTTP {response.status_code}）", "EMBEDDING_INVALID_RESPONSE",
        ) from None


# 同步版给 CLI 脚本使用
class DashScopeEmbeddingClient:
    """用于规则导入和命令行检索的同步向量客户端"""

    def __init__(
        self,
        settings: Settings,
        *,
        client: httpx.Client | None = None,
        transport: httpx.BaseTransport | None = None,
    ) -> None:
        if client is not None and transport is not None:
            raise ValueError("client 和 transport 只能传入其中一个")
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
                raise EmbeddingError("百炼向量接口请求超时") from None
            except httpx.RequestError:
                raise EmbeddingError("百炼向量接口请求失败") from None
            vectors.extend(_read_embeddings(response, len(batch)))
        return vectors

    # 包装成单元素列表复用 embed_documents
    def embed_query(self, text: str) -> list[float]:
        return self.embed_documents([text])[0]


# 异步版给 FastAPI 工具使用
class AsyncDashScopeEmbeddingClient:
    """供 Agent 工具使用的异步向量客户端"""

    def __init__(
        self,
        settings: Settings,
        *,
        client: httpx.AsyncClient | None = None,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        if client is not None and transport is not None:
            raise ValueError("client 和 transport 只能传入其中一个")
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

    async def _embed_batch(self, batch: list[str], timeout_seconds: float | None = None) -> list[list[float]]:
        try:
            async with asyncio.timeout(timeout_seconds):
                response = await self._client.send(self._endpoint.build_request(self._client, batch, timeout_seconds))
        except (TimeoutError, httpx.TimeoutException):
            raise EmbeddingError("百炼向量接口请求超时", "EMBEDDING_TIMEOUT") from None
        except httpx.RequestError:
            raise EmbeddingError("百炼向量接口请求失败") from None
        return _read_embeddings(response, len(batch))

    async def embed_documents(self, texts: Sequence[str]) -> list[list[float]]:
        vectors = []
        for batch in _batches(texts):
            vectors.extend(await self._embed_batch(batch))
        return vectors

    async def embed_query(self, text: str, timeout_seconds: float | None = None) -> list[float]:
        return (await self._embed_batch([text], timeout_seconds))[0]
