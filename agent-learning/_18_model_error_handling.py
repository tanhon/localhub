import argparse
import asyncio
import sys

from langchain_core.exceptions import ModelAuthenticationError, ModelTimeoutError

from _17_model_debug import main as run_mock_case


async def main(scenario: str) -> int:
    try:
        await run_mock_case(scenario)
    except ModelAuthenticationError:
        print("模型服务认证失败，请检查服务端的 API Key 配置。", file=sys.stderr)
        return 1
    except ModelTimeoutError:
        print("模型服务响应超时，请稍后重试。", file=sys.stderr)
        return 1

    return 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="练习处理模型调用异常")
    parser.add_argument("scenario", nargs="?", default="normal", choices=["normal", "case-a", "case-b"])
    args = parser.parse_args()
    raise SystemExit(asyncio.run(main(args.scenario)))
