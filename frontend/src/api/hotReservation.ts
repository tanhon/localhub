import type { HotCommandRequest, HotCommandResponse } from '../types/api'
import { ApiError, request } from './client'

export function isHotEntryUnavailable(error: unknown): boolean {
  return error instanceof ApiError && error.status === 503 && error.data === null &&
    (error.message === '热点入口未启用' || error.message === '场次热点入口未就绪')
}

function asHotCommandResponse(data: unknown, fallbackRequestId: string): HotCommandResponse | null {
  if (!data || typeof data !== 'object') return null
  const record = data as Partial<HotCommandResponse>
  if (typeof record.status !== 'string') return null
  return {
    requestId: typeof record.requestId === 'string' ? record.requestId : fallbackRequestId,
    status: record.status,
    businessId: typeof record.businessId === 'number' ? record.businessId : null,
    reason: typeof record.reason === 'string' ? record.reason : null,
  }
}

export async function submitHotCommand(
  sessionId: number,
  payload: HotCommandRequest,
  signal?: AbortSignal,
): Promise<HotCommandResponse> {
  const body: Record<string, unknown> = {
    requestId: payload.requestId,
    type: payload.type,
  }
  if (payload.targetId !== undefined && payload.targetId !== null) {
    body.targetId = payload.targetId
  }

  try {
    return await request<HotCommandResponse>(`/api/hot-sessions/${sessionId}/commands`, {
      method: 'POST',
      body,
      signal,
    })
  } catch (error) {
    if (signal?.aborted || isHotEntryUnavailable(error)) throw error
    if (error instanceof ApiError && (error.status === 503 || error.status === 0)) {
      const parsed = asHotCommandResponse(error.data, payload.requestId)
      if (parsed) return parsed
      return {
        requestId: payload.requestId,
        status: 'UNKNOWN',
        businessId: null,
        reason: error.message,
      }
    }
    throw error
  }
}

export async function queryHotCommand(
  sessionId: number,
  requestId: string,
  signal?: AbortSignal,
): Promise<HotCommandResponse> {
  try {
    return await request<HotCommandResponse>(
      `/api/hot-sessions/${sessionId}/commands/${encodeURIComponent(requestId)}`,
      { signal },
    )
  } catch (error) {
    if (signal?.aborted) throw error
    if (error instanceof ApiError && (error.status === 503 || error.status === 0)) {
      const parsed = asHotCommandResponse(error.data, requestId)
      if (parsed) return parsed
      return {
        requestId,
        status: 'UNKNOWN',
        businessId: null,
        reason: error.message,
      }
    }
    throw error
  }
}
