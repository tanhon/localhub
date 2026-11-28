import asyncio
import os
from random import choice
import httpx



async def main(base_url: str, api_key: str) -> None:
    auth_headers = {"Authorization": f"Bearer {api_key}"}
    payload = {
        "model": "qwen-plus",
        "messages": [
            {"role": "system", "content": "你是 LocalHub 的活动助手，请用中文回答。"},
            {"role": "user", "content": "请用一句话介绍你自己。"},
        ],
        "enable_thinking": False,
        "max_tokens": 128,
    }

    async with httpx.AsyncClient(base_url=base_url, timeout=30.0) as client:
        response = await client.post(
            "/chat/completions",
            headers=auth_headers,
            json=payload,
        )
        print("模型请求 HTTP", response.status_code)
        response.raise_for_status()

        result = response.json()
        print("模型", result["model"])
        print("模型回答", result["choices"][0]["message"]["content"])
        print("Token 用量", result.get("usage"))


base_url = os.getenv("DASHSCOPE_BASE_URL", "").strip()
api_key = os.getenv("DASHSCOPE_API_KEY", "").strip()
if not base_url or not api_key:
    raise SystemExit("请在 agent-service/.env 填写 DASHSCOPE_BASE_URL 和 DASHSCOPE_API_KEY，再使用 uv run --env-file .env 运行。")

asyncio.run(main(base_url, api_key))