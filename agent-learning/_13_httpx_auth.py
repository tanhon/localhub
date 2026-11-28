import asyncio
from getpass import getpass
from wsgiref import headers

import httpx


async def main(email: str, password: str) -> None:
    async with httpx.AsyncClient(
        base_url="http://127.0.0.1:8080",
        timeout=5.0,
    ) as client:
        login = await client.post(
            "/api/auth/login",
            json={"email": email, "password": password},
        )
        print("登录 HTTP", login.status_code)
        login.raise_for_status()

        access_token = login.json()["data"]["accessToken"]
        auth_headers = {"Authorization": f"Bearer {access_token}"}

        personal = await client.get(
            "/api/auth/me",
            headers=auth_headers,
        )
        print("本人查询 HTTP", personal.status_code)
        personal.raise_for_status()
        print("本人用户 ID", personal.json()["data"]["id"])

        logout = await client.post(
            "/api/auth/logout",
            headers=auth_headers,
        )
        logout.raise_for_status()
        print("已登出")

        personal = await client.get(
            "/api/auth/me",
            headers=auth_headers,
        )
        print("本人查询 HTTP", personal.status_code)
        personal.raise_for_status()
        


email = input("本地账号邮箱：")
password = getpass("密码：")
asyncio.run(main(email, password))