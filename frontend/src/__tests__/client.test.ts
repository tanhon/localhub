import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, configureAuth, request } from '../api/client'

const response = (data: unknown, code = 200, message = 'success', status = code) =>
  Response.json({ code, message, data }, { status })

let token: string | null
let version: number
const refresh = vi.fn<() => Promise<boolean>>()
const fetchMock = vi.fn<typeof fetch>()

beforeEach(() => {
  token = 'expired'
  version = 1
  refresh.mockReset()
  fetchMock.mockReset()
  configureAuth({ accessToken: () => token, sessionVersion: () => version, refresh })
  vi.stubGlobal('fetch', fetchMock)
})

describe('API client', () => {
  it('unwraps the returned data and uses same-origin credentials', async () => {
    fetchMock.mockResolvedValueOnce(response([{ id: 9 }]))

    await expect(request('/api/categories', { auth: false })).resolves.toEqual([{ id: 9 }])
    const [, options] = fetchMock.mock.calls[0]
    expect(options?.credentials).toBe('same-origin')
    expect(new Headers(options?.headers).has('Authorization')).toBe(false)
  })

  it('shares one refresh and retries each 401 with the new Bearer token', async () => {
    const seen: Array<[string, string | null]> = []
    fetchMock.mockImplementation(async (input, options) => {
      const path = String(input)
      const auth = new Headers(options?.headers).get('Authorization')
      seen.push([path, auth])
      if (path === '/api/auth/refresh') return response({ accessToken: 'renewed' })
      return auth === 'Bearer renewed' ? response(path) : response(null, 401)
    })
    refresh.mockImplementation(async () => {
      const session = await request<{ accessToken: string }>('/api/auth/refresh', { method: 'POST', auth: false })
      token = session.accessToken
      return true
    })

    const paths = ['/api/reservations', '/api/waitlists', '/api/notifications/unread-count']
    await expect(Promise.all(paths.map((path) => request(path)))).resolves.toEqual(paths)
    expect(refresh).toHaveBeenCalledTimes(1)
    expect(seen).toHaveLength(7)
    expect(seen.filter(([, authorization]) => authorization === 'Bearer renewed')).toHaveLength(3)
  })

  it('retries a protected request only once', async () => {
    fetchMock.mockImplementation(async () => response(null, 401, '请先登录'))
    refresh.mockImplementation(async () => { token = 'renewed'; return true })

    await expect(request('/api/reservations')).rejects.toMatchObject({ status: 401, code: 401 })
    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(refresh).toHaveBeenCalledTimes(1)
  })

  it.each(['/api/auth/login', '/api/auth/refresh'])('never refreshes on a 401 from %s', async (path) => {
    fetchMock.mockResolvedValueOnce(response(null, 401, '登录已失效'))
    await expect(request(path, { method: 'POST' })).rejects.toThrow('登录已失效')
    expect(refresh).not.toHaveBeenCalled()
  })

  it('does not replay a pending request after the session changes', async () => {
    let finishRequest!: (value: Response) => void
    fetchMock.mockImplementationOnce(() => new Promise((resolve) => { finishRequest = resolve }))
    const pending = request('/api/reservations', { method: 'POST', body: { sessionId: 9 } })
    version += 1
    token = 'other-account'
    finishRequest(response(null, 401, '登录已失效'))

    await expect(pending).rejects.toMatchObject({ status: 401 })
    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(refresh).not.toHaveBeenCalled()
  })

  it('preserves an application error sent with HTTP 200', async () => {
    fetchMock.mockResolvedValueOnce(response(null, 409, '该场次名额已满', 200))
    await expect(request('/api/reservations')).rejects.toMatchObject({
      name: 'ApiError', status: 200, code: 409, message: '该场次名额已满',
    })
  })

  it('provides Chinese fallbacks for malformed upstream responses and network failures', async () => {
    fetchMock
      .mockResolvedValueOnce(new Response('<html>Bad Gateway</html>', { status: 502 }))
      .mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await expect(request('/api/activities')).rejects.toEqual(new ApiError('服务暂时不可用，请稍后重试。', 502))
    await expect(request('/api/activities')).rejects.toEqual(new ApiError('无法连接服务，请检查网络后重试。', 0))
  })
})
