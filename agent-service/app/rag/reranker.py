import asyncio
from collections.abc import Sequence
from dataclasses import dataclass
from math import isfinite

import httpx

from app.config import Settings


class RerankError(RuntimeError):
    def __init__(self, reason: str, message: str) -> None:
        super().__init__(message)
        self.reason = reason


@dataclass(frozen=True)
class RerankResult:
    scores: list[float]  # 按输入文档下标排列
    total_tokens: int | None


def _read_result(response: httpx.Response, count: int) -> RerankResult:
    if not response.is_success:
        reason = {
            400: "RERANK_INPUT_ERROR", 401: "RERANK_AUTH_ERROR",
            403: "RERANK_AUTH_ERROR", 429: "RERANK_RATE_LIMITED",
        }.get(response.status_code, "RERANK_UPSTREAM_ERROR")
        raise RerankError(reason, f"重排请求失败（HTTP {response.status_code}）")

    try:
        data = response.json()
        if not isinstance(data, dict):
            raise ValueError
        if data.get("error") or data.get("code"):
            raise RerankError("RERANK_UPSTREAM_ERROR", "重排服务返回业务错误")
        results = data.get("results")
        if not isinstance(results, list) or len(results) != count:
            raise ValueError
        scores = [-1.0] * count
        for item in results:
            index, score = item["index"], item["relevance_score"]
            if type(index) is not int or not 0 <= index < count or scores[index] != -1:
                raise ValueError
            if type(score) not in (int, float) or not 0 <= score <= 1 or not isfinite(score):
                raise ValueError
            scores[index] = float(score)
    except (ValueError, TypeError, KeyError):
        raise RerankError("RERANK_INVALID_RESPONSE", "重排响应格式无效") from None

    usage = data.get("usage")
    tokens = usage.get("total_tokens") if isinstance(usage, dict) else None
    return RerankResult(scores, tokens if type(tokens) is int and tokens >= 0 else None)


class AsyncDashScopeReranker:
    def __init__(
        self, settings: Settings, *, client: httpx.AsyncClient | None = None,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        if client is not None and transport is not None:
            raise ValueError("client 和 transport 只能传入其中一个")
        self._settings = settings
        self._owns_client = client is None
        self._client = client if client is not None else httpx.AsyncClient(transport=transport)

    async def aclose(self) -> None:
        if self._owns_client:
            await self._client.aclose()

    async def rerank(
        self, query: str, documents: Sequence[str], *, timeout_seconds: float,
    ) -> RerankResult:
        if not documents:
            return RerankResult([], None)
        key = self._settings.dashscope_api_key
        if key is None or not key.get_secret_value().strip():
            raise RerankError("RERANK_NOT_CONFIGURED", "未配置重排服务")
        try:
            async with asyncio.timeout(timeout_seconds):
                response = await self._client.post(
                    str(self._settings.dashscope_rerank_url),
                    headers={"Authorization": f"Bearer {key.get_secret_value()}"},
                    json={
                        "model": self._settings.rerank_model, "query": query,
                        "documents": list(documents), "top_n": len(documents),
                        "return_documents": False,
                    },
                    timeout=timeout_seconds,
                )
        except (TimeoutError, httpx.TimeoutException):
            raise RerankError("RERANK_TIMEOUT", "重排请求超时") from None
        except httpx.HTTPError:
            raise RerankError("RERANK_UPSTREAM_ERROR", "重排请求失败") from None
        return _read_result(response, len(documents))
