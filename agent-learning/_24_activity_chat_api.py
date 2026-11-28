import httpx
from fastapi import FastAPI, HTTPException, status
from pydantic import BaseModel, Field

from _22_activity_detail_tool_call import ask_activity


class ChatRequest(BaseModel):
    message: str = Field(min_length=3)


class ChatResponse(BaseModel):
    answer: str


app = FastAPI(title="LocalHub 活动查询练习")


@app.post("/chat")
async def chat(request: ChatRequest) -> ChatResponse:
    try:
        answer = await ask_activity(request.message)
    except httpx.TimeoutException as exc:
        raise HTTPException(
            status_code=status.HTTP_504_GATEWAY_TIMEOUT,
            detail="LocalHub 活动接口响应超时。",
        ) from exc
    except httpx.HTTPError as exc:
        raise HTTPException(
            status_code=status.HTTP_502_BAD_GATEWAY,
            detail="LocalHub 活动查询失败。",
        ) from exc

    return ChatResponse(answer=answer)
