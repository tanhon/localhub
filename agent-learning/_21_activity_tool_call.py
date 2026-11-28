import asyncio
import os
from typing import Annotated

import httpx
from langchain_core.messages import BaseMessage, HumanMessage, SystemMessage
from langchain_core.tools import tool
from langchain_openai import ChatOpenAI
from pydantic import Field, SecretStr


@tool
async def search_activities(
    keyword: Annotated[str, Field(min_length=1, max_length=100, description="活动关键词，如羽毛球")],
) -> dict:
    """按关键词查询 LocalHub 已发布的公开活动，返回首页最多三条记录。"""
    async with httpx.AsyncClient(base_url="http://127.0.0.1:8080", timeout=5.0) as client:
        response = await client.get(
            "/api/activities",
            params={"keyword": keyword, "pageNum": 1, "pageSize": 3},
        )
        response.raise_for_status()

    page = response.json()["data"]
    records = [
        {"id": row["id"], "title": row["title"], "district": row["district"]}
        for row in page["records"]
    ]
    return {"keyword": keyword, "total": page["total"], "records": records}


async def main(question: str) -> None:
    model = ChatOpenAI(
        model="qwen-plus",
        base_url=os.environ["DASHSCOPE_BASE_URL"],
        api_key=SecretStr(os.environ["DASHSCOPE_API_KEY"]),
        use_responses_api=False,
        timeout=30.0,
        max_retries=0,
        extra_body={"enable_thinking": False, "max_tokens": 256},
    )
    messages: list[BaseMessage] = [
        SystemMessage(content=(
            "你是 LocalHub 活动助手。查询公开活动时调用 search_activities。"
            "用户问到多类活动时，每类用一笔调用，并在同一轮提出这些查询。"
            "收到工具结果后，如果还有类别没查，再继续查询。"
            "全部查询后，根据工具记录用中文回答，给出活动 ID。空列表时说明按该关键词未查到活动。"
        )),
        HumanMessage(content=question),
    ]
    model_with_tools = model.bind_tools([search_activities], parallel_tool_calls=True)
    reply = await model_with_tools.ainvoke(messages)
    if not reply.tool_calls:
        raise RuntimeError("本练习需要模型返回一次活动查询工具调用。")

    for round_number in range(1, 5):
        tool_calls = reply.tool_calls
        print(f"第 {round_number} 轮收到 {len(tool_calls)} 笔工具调用")

        if any(call["name"] != search_activities.name for call in tool_calls):
            raise ValueError("收到未注册的工具调用。")

        print("模型请求调用", tool_calls)
        tool_replies = await search_activities.abatch(list(tool_calls))
        print("Java 查询结果", [result.content for result in tool_replies])

        messages.append(reply)
        messages.extend(tool_replies)

        reply = await model_with_tools.ainvoke(messages)
        if not reply.tool_calls:
            print("最终回答", reply.content)
            return

    raise RuntimeError("已达到四轮工具执行上限，模型仍有待执行的工具调用。")


if __name__ == "__main__":
    asyncio.run(main("帮我找几场羽毛球活动、足球活动、篮球活动还有乒乓球活动。"))
