from hmac import compare_digest

import httpx
from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse
from pydantic import ValidationError
from qdrant_client.http.exceptions import ResponseHandlingException, UnexpectedResponse

from app.rag.chunking import RuleSizeError
from app.rag.rules_store import CollectionConfigError
from app.rag.snapshot import PreviewRequest, RuleRequestError
from app.rag.sync import GCRequest, RuleSyncCoordinator, SyncRequest


router = APIRouter(prefix="/internal/v1/rules", include_in_schema=False)
MAX_BODY_BYTES = 2097152


def _error(status: int, code: str, message: str) -> JSONResponse:
    return JSONResponse({"errorCode": code, "message": message}, status_code=status)


async def _dispatch(request: Request, schema: type[PreviewRequest | SyncRequest | GCRequest]) -> JSONResponse:
    secret = request.app.state.settings.localhub_internal_token
    token = secret.get_secret_value() if secret else ""
    if not token.strip():
        return _error(503, "INTERNAL_TOKEN_NOT_CONFIGURED", "内部接口未配置")
    supplied = request.headers.getlist("X-Internal-Token")
    if len(supplied) != 1 or not compare_digest(supplied[0].encode(), token.encode()):
        return _error(401, "UNAUTHORIZED", "内部鉴权失败")

    body = bytearray()
    async for part in request.stream():
        if len(body) + len(part) > MAX_BODY_BYTES:
            return _error(413, "PAYLOAD_TOO_LARGE", "请求体超过 2 MiB")
        body.extend(part)

    coordinator: RuleSyncCoordinator = request.app.state.rule_sync
    try:
        params = schema.model_validate_json(body)
    except ValidationError:
        return _error(422, "INVALID_REQUEST", "请求格式或字段无效")

    try:
        if isinstance(params, PreviewRequest):
            result = coordinator.preview(params)
        elif isinstance(params, SyncRequest):
            result = await coordinator.sync_prepare(params)
        else:
            result = await coordinator.gc(params)
        return JSONResponse(result)
    except RuleRequestError as exc:
        return _error(exc.status, exc.code, str(exc))
    except RuleSizeError as exc:
        return _error(413, "PAYLOAD_TOO_LARGE", str(exc))
    except TimeoutError:
        return _error(504, "RULE_SYNC_TIMEOUT", "规则同步超时")
    except (CollectionConfigError, ValidationError, RuntimeError, UnexpectedResponse,
            ResponseHandlingException, httpx.HTTPError):
        return _error(503, "RULE_SYNC_UNAVAILABLE", "规则索引服务暂不可用")
    except ValueError:
        return _error(422, "INVALID_RULE_MARKDOWN", "请检查文档标识、标题、小节正文和切片数")


@router.post("/preview")
async def preview(request: Request) -> JSONResponse:
    return await _dispatch(request, PreviewRequest)


@router.post("/sync")
async def sync(request: Request) -> JSONResponse:
    return await _dispatch(request, SyncRequest)


@router.post("/gc")
async def gc(request: Request) -> JSONResponse:
    return await _dispatch(request, GCRequest)
