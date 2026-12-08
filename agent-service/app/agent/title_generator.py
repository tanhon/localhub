import asyncio
import re
from typing import Any, Protocol

from langchain_core.messages import HumanMessage, SystemMessage
from langchain_openai import ChatOpenAI
from langsmith import tracing_context

from app.agent.output_guard import sanitize_user_facing_answer
from app.config import Settings

TITLE_MAX_CHARS = 16
TITLE_TIMEOUT_SECONDS = 6.0

TITLE_SYSTEM_PROMPT = (
    "你是对话标题命名助手。请根据用户的第一条消息，提炼一个简短、清晰的中文对话标题。\n"
    "要求：\n"
    "1. 长度控制在 4 到 14 个字以内，抓住核心意图，不要复述客套话。\n"
    "2. 只输出标题本身，不要加引号、书名号、序号、前缀（如“标题：”）或句末标点。\n"
    "3. 不要编造消息中未提及的信息，不要输出任何系统字段名、接口名或内部编号。"
)

_LEADING_PREFIX_RE = re.compile(
    r"^(?:(?:对话)?标题\s*[:：]|[-•·*]+\s*|\d+[.、)\s]+)+"
)
_POLITE_PREFIX_RE = re.compile(
    r"^(?:你好[，,！!\s]*|您好[，,！!\s]*|麻烦(?:你|您)?|请(?:你|您)?|帮我|"
    r"我想(?:问一下|了解一下|问问|知道)?|请问(?:一下)?|"
    r"看看|查一下|查查|查询一下|查询|找一下|找找)+"
)
_SURROUNDING_QUOTES = "\"'“”‘’「」『』《》【】` "
_TRAILING_PUNCTUATION = "。！？!?，,；;：:…·.、"


class TitleModel(Protocol):
    async def ainvoke(self, input: Any, **kwargs: Any) -> Any: ...


# 截断长度过长的标题
def _truncate_title(text: str, max_chars: int = TITLE_MAX_CHARS) -> str:
    if len(text) <= max_chars:
        return text
    return f"{text[: max_chars - 1].rstrip()}…"


# 清洗生成的原标题
def clean_generated_title(raw: str | None) -> str | None:
    if not raw or not isinstance(raw, str):
        return None
    lines = [line.strip() for line in raw.splitlines() if line.strip()] # 只取第一条非空文本
    
    if not lines:
        return None
    candidate = lines[0]
    candidate = _LEADING_PREFIX_RE.sub("", candidate).strip() # 去掉开头的“标题”这种前缀，下同
    candidate = candidate.strip(_SURROUNDING_QUOTES) # 去除两侧的标点符号，下同
    candidate = _LEADING_PREFIX_RE.sub("", candidate).strip()
    candidate = candidate.rstrip(_TRAILING_PUNCTUATION).strip(_SURROUNDING_QUOTES)
    candidate = sanitize_user_facing_answer(candidate) # 防泄漏脱敏
    candidate = re.sub(r"\s+", " ", candidate).strip() # 压缩空白
    candidate = candidate.rstrip(_TRAILING_PUNCTUATION).strip()
    
    if len(candidate) < 2:
        return None
    return _truncate_title(candidate, TITLE_MAX_CHARS)


# 不用大模型，仅靠规则从用户第一句话里提炼短标题
def fallback_conversation_title(first_message: str) -> str:
    compact = re.sub(r"\s+", " ", (first_message or "").strip())
    if not compact:
        return "新对话"
    stripped = _POLITE_PREFIX_RE.sub("", compact).strip()
    base = stripped if len(stripped) >= 4 else compact
    cleaned = clean_generated_title(base)
    if cleaned:
        return cleaned
    return _truncate_title(compact.rstrip(_TRAILING_PUNCTUATION) or compact, TITLE_MAX_CHARS)


# 使用大模型构建会话的标题内容
def build_default_title_model(settings: Settings) -> ChatOpenAI | None:
    if not settings.dashscope_base_url or not settings.dashscope_api_key:
        return None
    timeout = min(settings.llm_timeout_seconds, TITLE_TIMEOUT_SECONDS)
    return ChatOpenAI(
        model=settings.llm_model,
        base_url=str(settings.dashscope_base_url),
        api_key=settings.dashscope_api_key,
        timeout=timeout,
        max_retries=0,
        temperature=0.2,
        max_completion_tokens=64,
    )


# 统一取出纯文本字符串
def _extract_reply_text(reply: Any) -> str:
    content = getattr(reply, "content", reply)
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        parts: list[str] = []
        for item in content:
            if isinstance(item, str):
                parts.append(item)
            elif isinstance(item, dict) and isinstance(item.get("text"), str):
                parts.append(item["text"])
        return "".join(parts)
    return ""


# 生成对话标题
async def generate_conversation_title(
    first_message: str,
    settings: Settings,
    *,
    title_model: TitleModel | None = None,
) -> str:
    fallback = fallback_conversation_title(first_message) # 本地兜底标题
    compact = re.sub(r"\s+", " ", (first_message or "").strip())
    if not compact or title_model is None:
        return fallback

    timeout = min(settings.llm_timeout_seconds, TITLE_TIMEOUT_SECONDS)
    messages = [
        SystemMessage(content=TITLE_SYSTEM_PROMPT),
        HumanMessage(content=f"用户第一条消息：{compact[:300]}"),
    ]
    try:
        with tracing_context(enabled=False, parent=False): # 关闭 LangSmith 链路追踪，防止把用户消息外发
            async with asyncio.timeout(timeout):
                reply = await title_model.ainvoke(messages)
        cleaned = clean_generated_title(_extract_reply_text(reply))
        if cleaned:
            return cleaned
    except BaseException:
        # 标题命名属于非关键增强逻辑，超时、限流或异常时静默降级，绝不影响主回复
        pass
    return fallback
