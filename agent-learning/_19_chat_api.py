import os

from fastapi import FastAPI, HTTPException, status
from langchain_core.exceptions import ModelAuthenticationError, ModelRateLimitError, ModelTimeoutError
from langchain_openai import ChatOpenAI
from pydantic import BaseModel, Field, SecretStr


class ChatRequest(BaseModel):
    message: str = Field(min_length=3)


app = FastAPI()
model = ChatOpenAI(
    model="qwen-plus",
    base_url=os.environ["DASHSCOPE_BASE_URL"],
    api_key=SecretStr(os.environ["DASHSCOPE_API_KEY"]),
    use_responses_api=False,
    timeout=30.0,
    max_retries=0,
    extra_body={"enable_thinking": False, "max_tokens": 128},
)


@app.post("/chat")
async def chat(request: ChatRequest) -> dict:
    messages = [
        (
            "system",
            "你是 LocalHub 的活动助手，请用中文回答。"
            "如果用户询问实时活动或剩余名额，请说明需要查询 LocalHub。",
        ),
        ("human", request.message),
    ]
    try:
        reply = await model.ainvoke(messages)
    except ModelAuthenticationError as exc:
        raise HTTPException(
            status_code=status.HTTP_502_BAD_GATEWAY,
            detail="模型服务认证失败。",
        ) from exc
    except ModelTimeoutError as exc:
        raise HTTPException(
            status_code=status.HTTP_504_GATEWAY_TIMEOUT,
            detail="模型服务响应超时，请稍后重试。",
        ) from exc
    except ModelRateLimitError as exc:
        raise HTTPException(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            detail="模型服务请求过多，请稍后重试。"
        ) from exc

    return {"answer": reply.content}
