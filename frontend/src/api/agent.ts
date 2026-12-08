import { ApiError } from './client'

export interface AgentSessionResult {
  userId: string
  displayName: string
  expiresAt: string
  csrfToken: string
}

export async function exchangeAgentSession(accessToken: string): Promise<AgentSessionResult> {
  let response: Response
  try {
    response = await fetch('/api/v1/auth/session', {
      method: 'POST',
      credentials: 'same-origin',
      headers: {
        Accept: 'application/json',
        Authorization: `Bearer ${accessToken}`,
      },
    })
  } catch {
    throw new ApiError('暂时无法连接到 AI 助手，请稍后重试。', 0)
  }

  const payload = (await response.json().catch(() => null)) as
    | (Partial<AgentSessionResult> & { detail?: unknown; message?: unknown })
    | null

  if (response.ok && payload && typeof payload.userId === 'string') {
    return payload as AgentSessionResult
  }

  const detail =
    typeof payload?.detail === 'string' && payload.detail.trim()
      ? payload.detail.trim()
      : typeof payload?.message === 'string' && payload.message.trim()
        ? payload.message.trim()
        : ''
  const fallback =
    response.status === 401
      ? '登录状态已失效，请重新登录。'
      : 'AI 助手服务暂时不可用，请稍后重试。'
  throw new ApiError(detail || fallback, response.status, response.status)
}
