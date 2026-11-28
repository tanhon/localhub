import asyncio
import json
import os
from dataclasses import dataclass
from typing import Annotated

import httpx
from langchain_core.messages import BaseMessage, HumanMessage, SystemMessage
from langchain_core.tools import tool
from langchain_openai import ChatOpenAI
from pydantic import Field, SecretStr

from _21_activity_tool_call import search_activities


@tool
async def get_activity_detail(
    activity_id: Annotated[int, Field(gt=0, description="搜索结果中的活动 ID")],
) -> dict:
    """按活动 ID 查询已发布活动的详情和公开场次。"""
    async with httpx.AsyncClient(base_url="http://127.0.0.1:8080", timeout=5.0) as client:
        response = await client.get(f"/api/activities/{activity_id}")
        response.raise_for_status()

    detail = response.json()["data"]
    sessions = [
        {
            "session_id": session["id"],
            "start_time": session["startTime"],
            "end_time": session["endTime"],
            "remaining_capacity": session["remainingCapacity"],
        }
        for session in detail["sessions"]
    ]
    return {"activity_id": detail["id"], "title": detail["title"], "sessions": sessions}


@dataclass
class ActivityLookup:
    answer: str
    activity_id: int | None
    session_ids: list[int]


async def lookup_activity(question: str) -> ActivityLookup:
    model = ChatOpenAI(
        model="qwen-plus",
        base_url=os.environ["DASHSCOPE_BASE_URL"],
        api_key=SecretStr(os.environ["DASHSCOPE_API_KEY"]),
        use_responses_api=False,
        timeout=30.0,
        max_retries=0,
        extra_body={"enable_thinking": False, "max_tokens": 384},
    )
    messages: list[BaseMessage] = [
        SystemMessage(content=(
            "你是 LocalHub 活动助手。先用 search_activities 按关键词搜索。"
            "搜索结果的 records 为空时，说明这个关键词没有匹配，并结束查询。"
            "否则从 records[0].id 取活动 ID，再调用 get_activity_detail 查询第一条结果。"
            "按详情中的场次顺序，用中文报告活动 ID，以及各场次的 ID、起止时间和剩余名额。"
            "详情的 sessions 为空时，说明该活动当前没有可展示的公开场次。"
        )),
        HumanMessage(content=question),
    ]
    tools_by_name = {
        search_activities.name: search_activities,
        get_activity_detail.name: get_activity_detail,
    }
    model_with_tools = model.bind_tools(list(tools_by_name.values()), parallel_tool_calls=False)
    reply = await model_with_tools.ainvoke(messages)
    if not reply.tool_calls:
        raise RuntimeError("本练习需要模型先提出活动搜索。")

    activity_id = None
    session_ids: list[int] = []
    for round_number in range(1, 3):
        if len(reply.tool_calls) != 1:
            raise RuntimeError("本练习每轮只处理一笔工具调用。")

        tool_call = reply.tool_calls[0]
        selected_tool = tools_by_name.get(tool_call["name"])
        if selected_tool is None:
            raise ValueError(f"收到未注册的工具：{tool_call['name']}")

        print(f"第 {round_number} 轮模型请求", tool_call)
        tool_reply = await selected_tool.ainvoke(tool_call)
        print("Java 查询结果", tool_reply.content)
        
        if selected_tool is get_activity_detail:
            detail = json.loads(tool_reply.text)
            activity_id = detail["activity_id"]
            session_ids = [session["session_id"] for session in detail["sessions"]]
        messages.extend([reply, tool_reply])

        reply = await model_with_tools.ainvoke(messages)
        if not reply.tool_calls:
            return ActivityLookup(reply.text, activity_id, session_ids)

    raise RuntimeError("已达到两轮工具执行上限，模型仍有待执行的工具调用。")


async def ask_activity(question: str) -> str:
    result = await lookup_activity(question)
    return result.answer


async def main(question: str) -> None:
    answer = await ask_activity(question)
    print("最终回答", answer)


if __name__ == "__main__":
    asyncio.run(main("帮我搜索羽毛球活动，再查搜索结果第一条活动的公开场次和剩余名额。"))
