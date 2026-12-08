import type { ApiResponse } from '../types/api'

export class ApiError extends Error {
  constructor(
    message: string,
    readonly status: number,
    readonly code: number = status,
    readonly data?: unknown,
  ) {
    super(message)
    this.name = 'ApiError'
  }
}

export function errorMessage(error: unknown, fallback = '操作未完成，请稍后重试。'): string {
  return error instanceof ApiError ? error.message : fallback
}

const fallbackMessages: Record<number, string> = {
  0: '无法连接服务，请检查网络后重试。',
  400: '提交的信息有误，请检查后重试。',
  401: '请登录后继续操作。',
  403: '当前账号没有操作权限。',
  404: '该内容已下架或不存在。',
  409: '当前状态已变化，请刷新后再试。',
  429: '操作过于频繁，请稍后重试。',
}

interface AuthHooks {
  accessToken: () => string | null
  sessionVersion: () => number
  refresh: () => Promise<boolean>
}

let authHooks: AuthHooks | undefined
let refreshInFlight: Promise<boolean> | undefined

export function configureAuth(hooks: AuthHooks) {
  authHooks = hooks
}

export function refreshAccessToken(): Promise<boolean> {
  if (!refreshInFlight) {
    refreshInFlight = Promise.resolve()
      .then(() => authHooks?.refresh() ?? false)
      .finally(() => { refreshInFlight = undefined })
  }
  return refreshInFlight
}

export function waitForRefresh(): Promise<boolean> | undefined {
  return refreshInFlight
}

interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'
  body?: unknown
  signal?: AbortSignal
  auth?: boolean
  retryAuth?: boolean
}

const authPathsWithoutRetry = new Set([
  '/api/auth/login',
  '/api/auth/register',
  '/api/auth/refresh',
  '/api/auth/logout',
  '/api/auth/refresh/logout',
])

async function send<T>(path: string, options: RequestOptions, token: string | null): Promise<T> {
  const headers = new Headers({ Accept: 'application/json' })
  if (token) headers.set('Authorization', `Bearer ${token}`)
  if (options.body !== undefined) headers.set('Content-Type', 'application/json')

  let response: Response
  try {
    response = await fetch(path, {
      method: options.method ?? 'GET',
      headers,
      credentials: 'same-origin',
      body: options.body === undefined ? undefined : JSON.stringify(options.body),
      signal: options.signal,
    })
  } catch (error) {
    if (options.signal?.aborted) throw error
    throw new ApiError(fallbackMessages[0], 0)
  }

  const envelope = await response.json().catch(() => null) as Partial<ApiResponse<T>> | null
  options.signal?.throwIfAborted()
  if (response.ok && envelope?.code === 200 && 'data' in envelope) return envelope.data as T

  const code = typeof envelope?.code === 'number' && envelope.code !== 200
    ? envelope.code
    : response.status
  const serverMessage = typeof envelope?.message === 'string' ? envelope.message.trim() : ''
  const fallback = fallbackMessages[code] ?? '服务暂时不可用，请稍后重试。'
  throw new ApiError(serverMessage || fallback, response.status, code, envelope?.data)
}

export async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const hooks = options.auth === false ? undefined : authHooks
  const sentToken = hooks?.accessToken() ?? null
  const sessionVersion = hooks?.sessionVersion()

  try {
    return await send<T>(path, options, sentToken)
  } catch (error) {
    const unauthorized = error instanceof ApiError && (error.status === 401 || error.code === 401)
    if (!unauthorized || !hooks || options.retryAuth === false ||
      authPathsWithoutRetry.has(path) || hooks.sessionVersion() !== sessionVersion) {
      throw error
    }

    const currentToken = hooks.accessToken()
    if (!currentToken || currentToken === sentToken) {
      const refreshed = await refreshAccessToken().catch(() => false)
      if (!refreshed) throw error
    }

    options.signal?.throwIfAborted()
    const retryToken = hooks.accessToken()
    if (hooks.sessionVersion() !== sessionVersion || !retryToken) throw error
    return send<T>(path, options, retryToken)
  }
}

export function withQuery(path: string, query: object): string {
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(query)) {
    if (value !== undefined && value !== null && value !== '') params.set(key, String(value))
  }
  const encoded = params.toString()
  return encoded ? `${path}?${encoded}` : path
}
