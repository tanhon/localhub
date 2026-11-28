import argparse
import asyncio
import math
import os

from langchain_core.documents import Document
from langchain_openai import OpenAIEmbeddings
from pydantic import SecretStr


RULES = [
    Document(
        page_content=(
            "取消已确认的预约需要满足以下条件：订单属于当前用户，"
            "订单状态为 CONFIRMED，场次状态为 SCHEDULED，"
            "并且当前时间早于预约截止时间。取消成功后恢复名额。"
        ),
        metadata={
            "title": "取消已确认的预约",
            "source": "docs/04-reservation-development.md#用户取消预约接口",
        },
    ),
    Document(
        page_content=(
            "处于 WAITING 状态的候补可以主动取消。"
            "申请候补时没有占用名额，所以取消候补不会恢复名额。"
            "已转正的候补应通过关联的预约订单办理取消。"
        ),
        metadata={
            "title": "退出还在等待的候补",
            "source": "docs/05-waitlist-development.md#主动取消候补",
        },
    ),
    Document(
        page_content=(
            "候补转正成功后，候补状态变为 SUCCESS，系统已经自动创建预约。"
            "定时扫描或启用后的名额事件都可以触发候补转正。"
        ),
        metadata={
            "title": "候补成功后的自动预约",
            "source": "docs/03-business-flow.md#候补状态",
        },
    ),
]
DEFAULT_QUESTION = "报名成功后，最迟什么时候还能撤掉订单？"


def cosine_similarity(left: list[float], right: list[float]) -> float:
    dot_product = sum(a * b for a, b in zip(left, right, strict=True))
    magnitude = math.hypot(*left) * math.hypot(*right)
    return dot_product / magnitude if magnitude else 0.0


async def main(question: str, top_k: int) -> None:
    embedding = OpenAIEmbeddings(
        model="text-embedding-v4",
        base_url=os.environ["DASHSCOPE_BASE_URL"],
        api_key=SecretStr(os.environ["DASHSCOPE_API_KEY"]),
        check_embedding_ctx_length=False,
        request_timeout=30.0,
        max_retries=0,
    )

    rule_vectors = await embedding.aembed_documents([rule.page_content for rule in RULES])
    query_vector = await embedding.aembed_query(question)

    ranked = [
        (cosine_similarity(query_vector, vector), rule)
        for rule, vector in zip(RULES, rule_vectors, strict=True)
    ]
    ranked.sort(key=lambda hit: hit[0], reverse=True)

    print("问题", question)
    print("规则数", len(RULES), "向量维度", len(query_vector))
    for score, rule in ranked[:top_k]:
        print(f"{score:.4f} {rule.metadata['title']}")
        print(rule.page_content)
        print("来源", rule.metadata["source"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("question", nargs="?", default=DEFAULT_QUESTION)
    parser.add_argument("--top-k", type=int, choices=range(1, len(RULES) + 1), default=2)
    args = parser.parse_args()
    asyncio.run(main(args.question, args.top_k))
