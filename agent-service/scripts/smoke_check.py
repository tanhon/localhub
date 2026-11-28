import argparse
import sys
from contextlib import closing
from math import ceil
from pathlib import Path
from time import perf_counter
from uuid import uuid4

import httpx
from pydantic import ValidationError
from pydantic_settings import SettingsError
from qdrant_client import QdrantClient, models
from qdrant_client.http.exceptions import ResponseHandlingException, UnexpectedResponse

# 支持直接执行 python scripts/smoke_check.py。
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from app.config import Settings


def check_qdrant(settings: Settings) -> bool:
    collection = f"agent_smoke_{uuid4().hex}"
    vector = [1.0, 0.0]
    start = perf_counter()
    try:
        with closing(QdrantClient(
            url=str(settings.qdrant_url),
            timeout=ceil(settings.request_timeout_seconds),
            trust_env=False,
        )) as client:
            try:
                if not client.create_collection(
                    collection, vectors_config=models.VectorParams(size=2, distance=models.Distance.COSINE)
                ):
                    raise RuntimeError("collection creation was not acknowledged")
                client.upsert(
                    collection,
                    points=[models.PointStruct(id=1, vector=vector, payload={"smoke": True})],
                    wait=True,
                )
                points = client.query_points(collection, query=vector, limit=1, with_payload=True).points
                found = len(points) == 1 and points[0].id == 1 and points[0].payload == {"smoke": True}
            finally:
                # 即使写入或查询失败，也清理本次脚本生成的集合。
                if not client.delete_collection(collection):
                    raise RuntimeError("temporary collection deletion was not acknowledged")
    except UnexpectedResponse as exc:
        print(f"Qdrant: http_error HTTP {exc.status_code}")
        return False
    except (ResponseHandlingException, RuntimeError) as exc:
        print(f"Qdrant: failed ({type(exc).__name__}), temporary_collection={collection}")
        return False

    elapsed_ms = (perf_counter() - start) * 1000
    if not found:
        print("Qdrant: failed, point or payload did not match, temporary collection deleted")
        return False
    print(f"Qdrant: ok, wrote and queried 1 point, temporary collection deleted, {elapsed_ms:.1f} ms")
    return True


def check_llm(settings: Settings) -> bool:
    if settings.dashscope_base_url is None or not settings.dashscope_api_key:
        print("DashScope: configure DASHSCOPE_BASE_URL and DASHSCOPE_API_KEY first")
        return False

    checks = [
        ("chat", "/chat/completions", {
            "model": settings.llm_model,
            "messages": [{"role": "user", "content": "Reply with OK only."}],
            "max_tokens": 32,
        }),
        ("embedding", "/embeddings", {
            "model": settings.embedding_model,
            "input": "LocalHub smoke test",
            "dimensions": 1024,
            "encoding_format": "float",
        }),
    ]
    passed = True
    with httpx.Client(
        base_url=str(settings.dashscope_base_url),
        headers={"Authorization": f"Bearer {settings.dashscope_api_key.get_secret_value()}"},
        timeout=settings.llm_timeout_seconds,
    ) as client:
        for kind, path, payload in checks:
            start = perf_counter()
            label = f"DashScope {kind} ({payload['model']})"
            try:
                response = client.post(path, json=payload)
                response.raise_for_status()
                elapsed_ms = (perf_counter() - start) * 1000
                data = response.json()
                usage = data["usage"]
                input_tokens, total_tokens = usage["prompt_tokens"], usage["total_tokens"]
                if type(input_tokens) is not int or type(total_tokens) is not int:
                    raise ValueError("invalid token counts")
                if kind == "chat":
                    content = data["choices"][0]["message"]["content"]
                    output_tokens = usage["completion_tokens"]
                    if not isinstance(content, str) or not content.strip() or type(output_tokens) is not int:
                        raise ValueError("invalid chat reply or token count")
                    detail = f"reply received, output_tokens={output_tokens}"
                else:
                    embedding = data["data"][0]["embedding"]
                    if not isinstance(embedding, list):
                        raise ValueError("invalid embedding")
                    dimension = len(embedding)
                    if dimension != 1024:
                        print(f"{label}: failed, dimensions={dimension}, expected=1024")
                        passed = False
                        continue
                    detail = f"dimensions={dimension}"
                print(
                    f"{label}: ok, HTTP {response.status_code}, {elapsed_ms:.1f} ms, {detail}, "
                    f"input_tokens={input_tokens}, total_tokens={total_tokens}"
                )
            except httpx.HTTPStatusError as exc:
                # 只输出状态码。上游错误正文和请求头可能含有敏感值。
                print(f"{label}: http_error HTTP {exc.response.status_code}")
                passed = False
            except (httpx.RequestError, KeyError, IndexError, TypeError, ValueError) as exc:
                print(f"{label}: failed ({type(exc).__name__})")
                passed = False
    return passed


def check_localhub(settings: Settings) -> bool:
    passed = True
    with httpx.Client(
        base_url=str(settings.localhub_base_url),
        timeout=settings.request_timeout_seconds,
        trust_env=False,
    ) as client:
        for path in ("/actuator/health", "/api/categories"):
            start = perf_counter()
            try:
                response = client.get(path)
                response.raise_for_status()
                elapsed_ms = (perf_counter() - start) * 1000
                print(f"LocalHub {path}: ok, HTTP {response.status_code}, {elapsed_ms:.1f} ms")
            except httpx.HTTPStatusError as exc:
                print(f"LocalHub {path}: http_error HTTP {exc.response.status_code}")
                passed = False
            except httpx.ConnectError:
                print(f"LocalHub {path}: unreachable, check that LocalHub is running")
                passed = False
            except httpx.RequestError as exc:
                print(f"LocalHub {path}: failed ({type(exc).__name__})")
                passed = False
    return passed


def main() -> int:
    parser = argparse.ArgumentParser(description="Run explicit smoke checks against real dependencies.")
    parser.add_argument("--check-all", action="store_true", help="Run all checks, including billable DashScope calls.")
    parser.add_argument("--check-qdrant", action="store_true", help="Write and query a temporary Qdrant collection.")
    parser.add_argument("--check-llm", action="store_true", help="Make one billable chat and one embedding call.")
    parser.add_argument("--check-localhub", action="store_true", help="Check health and categories endpoints.")
    args = parser.parse_args()

    if not (args.check_all or args.check_qdrant or args.check_llm or args.check_localhub):
        parser.error("select a check, or use --check-all")
    try:
        settings = Settings()
    except (ValidationError, SettingsError):
        print("Invalid agent-service configuration. Check .env and environment variables.")
        return 1

    checks = [
        (args.check_qdrant, check_qdrant),
        (args.check_llm, check_llm),
        (args.check_localhub, check_localhub),
    ]
    results = [run(settings) for selected, run in checks if selected or args.check_all]
    return 0 if all(results) else 1


if __name__ == "__main__":
    raise SystemExit(main())
