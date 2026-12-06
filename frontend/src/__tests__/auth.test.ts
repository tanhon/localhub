import { expect, it, vi } from 'vitest'
import { useAuth } from '../stores/auth'

it('restores the cookie session and revokes both credentials even when access logout responds 401', async () => {
  const calls: Array<{ path: string; method: string | undefined; auth: string | null; credentials?: RequestCredentials }> = []
  const fetchMock = vi.fn<typeof fetch>().mockImplementation(async (input, options) => {
    const path = String(input)
    calls.push({
      path,
      method: options?.method,
      auth: new Headers(options?.headers).get('Authorization'),
      credentials: options?.credentials,
    })
    let data: unknown = null
    if (path === '/api/auth/refresh') {
      data = { accessToken: 'restored', tokenType: 'Bearer', userId: 9, displayName: '阿明', expiresAt: '2027-01-01' }
    } else if (path === '/api/auth/me') {
      data = { id: 9, displayName: '阿明', email: 'example@example.test', avatarUrl: null, systemRole: 'USER' }
    } else if (path === '/api/notifications/unread-count') {
      data = 3
    } else if (path === '/api/auth/logout') {
      return Response.json({ code: 401, message: '请先登录', data }, { status: 401 })
    }
    return Response.json({ code: 200, message: 'success', data })
  })
  vi.stubGlobal('fetch', fetchMock)
  const auth = useAuth()
  await Promise.all([auth.bootstrap(), auth.bootstrap()])

  expect(auth.initialized).toBe(true)
  expect(auth.accessToken).toBe('restored')
  expect(auth.user?.id).toBe(9)
  expect(auth.unreadCount).toBe(3)
  expect(calls[0]).toEqual({
    path: '/api/auth/refresh', method: 'POST', auth: null, credentials: 'same-origin',
  })
  expect(calls).toHaveLength(3)
  expect(calls.slice(1).every(({ auth: header }) => header === 'Bearer restored')).toBe(true)
  expect(localStorage.length).toBe(0)
  expect(sessionStorage.length).toBe(0)

  await auth.logout()
  expect(calls.slice(3)).toEqual([
    { path: '/api/auth/logout', method: 'POST', auth: 'Bearer restored', credentials: 'same-origin' },
    { path: '/api/auth/refresh/logout', method: 'POST', auth: null, credentials: 'same-origin' },
  ])
  expect(auth.accessToken).toBeNull()
  expect(auth.user).toBeNull()
  expect(auth.unreadCount).toBe(0)
})

it('preserves access token for retry when access logout fails with 503', async () => {
  let logoutAttempts = 0
  const seenAuthHeaders: Array<string | null> = []
  const fetchMock = vi.fn<typeof fetch>().mockImplementation(async (input, options) => {
    const path = String(input)
    if (path === '/api/auth/login') {
      return Response.json({
        code: 200,
        message: 'success',
        data: { accessToken: 'tok-503', tokenType: 'Bearer', userId: 12, displayName: '小红', expiresAt: '2027-01-01' },
      })
    }
    if (path === '/api/auth/me') {
      return Response.json({
        code: 200,
        message: 'success',
        data: { id: 12, displayName: '小红', email: 'hong@example.test', avatarUrl: null, systemRole: 'USER' },
      })
    }
    if (path === '/api/notifications/unread-count') {
      return Response.json({ code: 200, message: 'success', data: 0 })
    }
    if (path === '/api/auth/logout') {
      logoutAttempts += 1
      seenAuthHeaders.push(new Headers(options?.headers).get('Authorization'))
      if (logoutAttempts === 1) {
        return Response.json({ code: 503, message: '服务暂不可用', data: null }, { status: 503 })
      }
      return Response.json({ code: 200, message: 'success', data: null })
    }
    if (path === '/api/auth/refresh/logout') {
      return Response.json({ code: 200, message: 'success', data: null })
    }
    return Response.json({ code: 401, message: 'unauthorized', data: null }, { status: 401 })
  })
  vi.stubGlobal('fetch', fetchMock)
  const auth = useAuth()
  await auth.login({ email: 'hong@example.test', password: 'ValidPassword123!' })
  expect(auth.accessToken).toBe('tok-503')

  await expect(auth.logout()).rejects.toThrow('服务暂不可用')
  expect(auth.accessToken).toBe('tok-503')
  expect(auth.user?.id).toBe(12)

  await auth.logout()
  expect(seenAuthHeaders).toEqual(['Bearer tok-503', 'Bearer tok-503'])
  expect(auth.accessToken).toBeNull()
  expect(auth.user).toBeNull()
})

it('clears partial session state if loading profile fails right after login', async () => {
  const fetchMock = vi.fn<typeof fetch>().mockImplementation(async (input) => {
    const path = String(input)
    if (path === '/api/auth/login') {
      return Response.json({
        code: 200,
        message: 'success',
        data: { accessToken: 'tok-partial', tokenType: 'Bearer', userId: 13, displayName: '阿强', expiresAt: '2027-01-01' },
      })
    }
    if (path === '/api/auth/me') {
      return Response.json({ code: 503, message: '认证服务暂不可用', data: null }, { status: 503 })
    }
    return Response.json({ code: 200, message: 'success', data: 0 })
  })
  vi.stubGlobal('fetch', fetchMock)
  const auth = useAuth()

  await expect(auth.login({ email: 'qiang@example.test', password: 'ValidPassword123!' })).rejects.toThrow('认证服务暂不可用')
  expect(auth.accessToken).toBeNull()
  expect(auth.user).toBeNull()
})
