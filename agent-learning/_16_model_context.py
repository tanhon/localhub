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

    system_message = (
        "system",
        "你是 LocalHub 的活动助手。用一句中文回答，只依据提供的活动资料。"
        "缺少相关资料时，回答‘资料不足’。",
    )
    question = "周末羽毛球还有几个名额？"
    activity_context = "活动：周末羽毛球\n剩余名额：0"

    question_with_context = f"活动资料\n{activity_context}\n\n问题\n{question}"
    with_context = await model.ainvoke([system_message, ("human", question_with_context)])
    print("有资料时的回答", with_context.content)
    
    without_context = await model.ainvoke([system_message, ("human", question)])
    print("无资料时的回答", without_context.content)

if __name__ == "__main__":
    asyncio.run(main())
