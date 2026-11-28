import httpx


async def fetch_public_activities(
    client: httpx.AsyncClient,
    page_size: int,
) -> list:
    response = await client.get(
        "/api/activities",
        params={"pageNum": 1, "pageSize": page_size},
    )
    response.raise_for_status()
    return response.json()["data"]["records"]