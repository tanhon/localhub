import asyncio
import os

from langchain_openai import ChatOpenAI
from pydantic import SecretStr


async def main() -> None:
    model = ChatOpenAI(
        model="qwen-plus",
        base_url=os.environ["DASHSCOPE_BASE_URL"],
        api_key=SecretStr(os.environ["DASHSCOPE_API_KEY"]),
        use_responses_api=False,
        timeout=30.0,
        max_retries=0,
        extra_body={"enable_thinking": False, "max_tokens": 128},
    )

    messages = [
        ("system", "你是 LocalHub 的活动助手，请用中文回答。"),
        ("human", "请用一句话介绍你自己。"),
    ]

    reply = await model.ainvoke(messages)
    print("响应类型", type(reply).__name__)
    print("模型回答", reply.content)
    print("Token 用量", reply.usage_metadata)


asyncio.run(main())