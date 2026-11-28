import asyncio
import httpx
import pytest

from localhub_client import fetch_public_activities


def test_fetch_public_activities_sends_pagination_and_reads_records():
    def handler(request: httpx.Request) -> httpx.Response:
        assert request.method == "GET"
        assert request.url.path == "/api/activities"
        assert request.url.params["pageNum"] == "1"
        assert request.url.params["pageSize"] == "2"
        return httpx.Response(
            200,
            json={"data": {"records": [{"title": "Badminton"}]}},
        )

    async def run_request():
        async with httpx.AsyncClient(
            base_url="http://localhub.test",
            transport=httpx.MockTransport(handler),
        ) as client:
            return await fetch_public_activities(client, page_size=2)

    result = asyncio.run(run_request())
    assert result == [{"title": "Badminton"}]


def test_fetch_public_activities_raises_on_service_unavailable():
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(503)

    async def run_request():
        async with httpx.AsyncClient(
            base_url="http://localhub.test",
            transport=httpx.MockTransport(handler),
        ) as client:
            await fetch_public_activities(client, page_size=2)

    with pytest.raises(httpx.HTTPStatusError) as exc_info:
        asyncio.run(run_request())
    assert exc_info.value.response.status_code == 503

def test_fetch_public_activities_raises_timeout():
    def handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ReadTimeout("等待响应超时", request=request)
    
    async def run_request():
        async with httpx.AsyncClient(
            base_url="http://localhub.test",
            transport=httpx.MockTransport(handler),
        ) as client:
            await fetch_public_activities(client, page_size=2)
    
    with pytest.raises(httpx.ReadTimeout) as exc_info:
        asyncio.run(run_request())
    assert exc_info.value.request.url.path == "/api/activities"