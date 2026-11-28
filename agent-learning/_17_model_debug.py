import argparse
import asyncio
from functools import partial

import httpx
from langchain_openai import ChatOpenAI
from pydantic import SecretStr


def mock_model_response(request: httpx.Request, *, scenario: str) -> httpx.Response:
    print("模拟传输收到请求", request.method, request.url.path, flush=True)

    if scenario == "case-a":
        return httpx.Response(401, json={"error": {"message": "练习用密钥未通过认证"}})

    if scenario == "case-b":
        raise httpx.ReadTimeout("模拟读取模型响应超时", request=request)

    return httpx.Response(
        200,
        json={
            "id": "local-practice",
            "object": "chat.completion",
            "created": 0,
            "model": "qwen-plus",
            "choices": [
                {
                    "index": 0,
                    "message": {"role": "assistant", "content": "周末羽毛球还有 3 个名额。"},
                    "finish_reason": "stop",
                }
            ],
        },
    )


async def main(scenario: str) -> None:
    transport = httpx.MockTransport(partial(mock_model_response, scenario=scenario))
    # ChatOpenAI 初始化时会同时准备同步和异步客户端。
    with httpx.Client(transport=transport) as sync_client:
        async with httpx.AsyncClient(transport=transport) as async_client:
            model = ChatOpenAI(
                model="qwen-plus",
                base_url="https://model.example.invalid/v1",
                api_key=SecretStr("local-practice-key"),
                use_responses_api=False,
                max_retries=0,
                http_client=sync_client,
                http_async_client=async_client,
            )

            messages = [("human", "周末羽毛球还有几个名额？")]
            reply = await model.ainvoke(messages)
            print("模型回答", reply.content)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="练习定位模型调用异常")
    parser.add_argument("scenario", nargs="?", default="normal", choices=["normal", "case-a", "case-b"])
    asyncio.run(main(parser.parse_args().scenario))
