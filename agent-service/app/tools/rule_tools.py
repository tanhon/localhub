import asyncio
from typing import TYPE_CHECKING, Any

from pydantic import Field, ValidationError, field_validator

from app.rag import HybridRulesRetriever, RetrievalTrace, RuleSearchUnavailableError, TraceableRuleSearcher
from app.tools.read_tools import ToolArguments, _argument_error, _tool_error

if TYPE_CHECKING:
    from app.agent.state import AgentRuntimeContext


class SearchRulesArguments(ToolArguments):
    query: str = Field(min_length=1, max_length=200, description="需要查询的公开规则问题或关键词，1-200 字符")
    top_k: int = Field(4, ge=1, le=6, description="最多返回的规则条数，范围 1-6")

    @field_validator("query")
    @classmethod
    def validate_query(cls, value: str) -> str:
        query = value.strip()
        if not query:
            raise ValueError("查询内容不能为空")
        return query


RULE_TOOLS = {
    "search_rules": (
        SearchRulesArguments,
        "查询 LocalHub 的公开业务规则与使用说明（如预约、取消、候补转正、活动变更通知、热门场次专属通道、确认卡片与账号安全规则），不用于查询实时余量或个人订单。",
    ),
}

RULE_TOOL_DEFINITIONS = [
    {
        "type": "function",
        "function": {"name": name, "description": description, "parameters": model.model_json_schema()},
    }
    for name, (model, description) in RULE_TOOLS.items()
]

RULES_UNAVAILABLE_MESSAGE = "公开规则知识库当前暂不可用，请稍后重试。"


async def execute_rule_tool(name: str, args: dict[str, Any], runtime: "AgentRuntimeContext") -> dict[str, Any]:
    payload, _ = await execute_rule_tool_with_trace(name, args, runtime)
    return payload


async def execute_rule_tool_with_trace(
    name: str, args: dict[str, Any], runtime: "AgentRuntimeContext", *, remaining_turn_budget: float | None = None,
) -> tuple[dict[str, Any], RetrievalTrace | None]:
    model, _ = RULE_TOOLS[name]
    try:
        params = model.model_validate(args)
    except ValidationError as error:
        return _argument_error(model, error), None

    if runtime.rule_searcher is None:
        return _tool_error("RULES_UNAVAILABLE", RULES_UNAVAILABLE_MESSAGE), None

    top_k = params.top_k if "top_k" in params.model_fields_set else runtime.rule_top_k
    trace = None
    try:
        if isinstance(runtime.rule_searcher, TraceableRuleSearcher):
            options = {}
            if isinstance(runtime.rule_searcher, HybridRulesRetriever):
                options["snapshot_pin"] = runtime.rule_snapshot_pin
            outcome = await runtime.rule_searcher.search_with_trace(
                params.query, top_k=top_k, min_score=runtime.rule_min_score, budget_seconds=remaining_turn_budget,
                **options,
            )
            hits, trace = outcome.hits, outcome.telemetry
        else:
            if remaining_turn_budget is not None and remaining_turn_budget <= 0:
                raise RuleSearchUnavailableError()
            async with asyncio.timeout(remaining_turn_budget):
                hits = await runtime.rule_searcher.search(params.query, top_k=top_k, min_score=runtime.rule_min_score)
    except RuleSearchUnavailableError as exc:
        return _tool_error("RULES_UNAVAILABLE", RULES_UNAVAILABLE_MESSAGE), exc.telemetry
    except TimeoutError:
        return _tool_error("RULES_UNAVAILABLE", RULES_UNAVAILABLE_MESSAGE), None

    if not hits:
        return {"data": {
            "matched": False,
            "hits": [],
            "message": "公开规则库中未检索到足够相关的规则条款。请勿编造规则，直接告知用户当前公开规则资料未涵盖该问题。",
        }}, trace
    return {"data": {"matched": True, "hits": hits}}, trace
