from unittest.mock import patch

from langchain_core.exceptions import (
    ModelAuthenticationError,
    ModelRateLimitError,
    ModelTimeoutError,
)
from langchain_core.messages import AIMessage


class MockChatModel:
    async def ainvoke(self, messages: list[tuple[str, str]]) -> AIMessage:
        message = messages[-1][1]

        if message == "case-a":
            raise ModelAuthenticationError("模拟模型服务认证失败")

        if message == "case-b":
            raise ModelTimeoutError("模拟模型服务响应超时")

        if message == "case-c":
            raise ModelRateLimitError("模拟模型服务触发限流")

        return AIMessage(content="这是本地模拟回答。")


with (
    patch.dict(
        "os.environ",
        {
            "DASHSCOPE_BASE_URL": "https://model.example.invalid/v1",
            "DASHSCOPE_API_KEY": "local-practice-key",
        },
    ),
    patch("langchain_openai.ChatOpenAI", return_value=MockChatModel()),
):
    from _19_chat_api import app as app
