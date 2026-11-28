import asyncio

import httpx


async def main():
    async with httpx.AsyncClient(
        base_url="http://127.0.0.1:8080",
        timeout=5.0,
    ) as client:
        response = await client.get(
            "/api/activities",
            params={"pageNum": 1, "pageSize": 1},
        )
        print("HTTP 状态码", response.status_code)
        response.raise_for_status()

        body = response.json()
        print("活动记录", body["data"]["records"])

        personal = await client.get("/api/auth/me")
        personal.raise_for_status()
        print("HTTP 状态码", personal.status_code)
        print("认证要求", personal.headers.get("www-authenticate"))
        print("响应体", personal.json())
        


asyncio.run(main())