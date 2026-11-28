import argparse
import asyncio
import json
import os
from unittest.mock import patch

from langchain_core.messages import AIMessage, BaseMessage, HumanMessage, ToolMessage

import _22_activity_detail_tool_call as exercise


class MockActivityModel:
    """重复生成同样的模型响应，方便用断点复查。"""

    def __init__(self, scenario: str):
        self.scenario = scenario

    def bind_tools(self, _tools: list, *, parallel_tool_calls: bool) -> "MockActivityModel":
        return self

    async def ainvoke(self, messages: list[BaseMessage]) -> AIMessage:
        last_message = messages[-1]
        if isinstance(last_message, HumanMessage):
            return AIMessage(content="", tool_calls=[{
                "name": exercise.search_activities.name,
                "args": {"keyword": "羽毛球"},
                "id": "mock-search",
                "type": "tool_call",
            }])

        if not isinstance(last_message, ToolMessage) or not isinstance(last_message.content, str):
            raise ValueError("模拟模型需要上一轮的工具结果。")

        result = json.loads(last_message.content)
        if last_message.name == exercise.search_activities.name:
            records = result["records"]
            if not records:
                return AIMessage(content="没有查到羽毛球活动。")

            first_record = records[0]
            activity_id = first_record["id"]
            if self.scenario == "case-a":
                activity_id = records[1]["id"]
            elif self.scenario == "case-b":
                activity_id = first_record["title"]

            return AIMessage(content="", tool_calls=[{
                "name": exercise.get_activity_detail.name,
                "args": {"activity_id": activity_id},
                "id": "mock-detail",
                "type": "tool_call",
            }])

        return AIMessage(content=f"活动 {result['activity_id']} 有 {len(result['sessions'])} 个公开场次。")


async def main(scenario: str) -> None:
    with (
        patch.object(exercise, "ChatOpenAI", return_value=MockActivityModel(scenario)),
        patch.dict(os.environ, {
            "DASHSCOPE_API_KEY": "mock-only",
            "DASHSCOPE_BASE_URL": "https://model.example.invalid/v1",
        }),
    ):
        await exercise.main("帮我搜索羽毛球活动，再查搜索结果第一条的公开场次。")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("scenario", nargs="?", default="normal", choices=["normal", "case-a", "case-b"])
    asyncio.run(main(parser.parse_args().scenario))
