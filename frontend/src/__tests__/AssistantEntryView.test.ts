import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { useAuth } from '../stores/auth'
import AssistantEntryView from '../views/AssistantEntryView.vue'
import LoginView from '../views/LoginView.vue'

function createTestRouter() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: { template: '<div>home</div>' } },
      { path: '/login', component: LoginView },
      { path: '/assistant-entry', component: AssistantEntryView, meta: { requiresAuth: true } },
    ],
  })
  router.beforeEach(async (to) => {
    if (!to.meta.requiresAuth) return
    const auth = useAuth()
    await auth.bootstrap()
    if (!auth.user) return { path: '/login', query: { redirect: to.fullPath } }
  })
  return router
}

beforeEach(() => {
  vi.unstubAllGlobals()
  sessionStorage.clear()
})

it('redirects unauthenticated users from /assistant-entry to /login with an assistant prompt', async () => {
  const fetchMock = vi.fn<typeof fetch>().mockImplementation(async () =>
    Response.json({ code: 401, message: '请登录', data: null }, { status: 401 }),
  )
  vi.stubGlobal('fetch', fetchMock)

  const router = createTestRouter()
  await router.push('/assistant-entry')
  await router.isReady()

  expect(router.currentRoute.value.path).toBe('/login')
  expect(router.currentRoute.value.query.redirect).toBe('/assistant-entry')

  const wrapper = mount(LoginView, { global: { plugins: [router] } })
  expect(wrapper.text()).toContain('请先登录你的 LocalHub 账号，再使用 AI 活动助手。')
})

it('exchanges main-site token for BFF session and handles 503 with retry without looping', async () => {
  let sessionAttempts = 0
  const fetchMock = vi.fn<typeof fetch>().mockImplementation(async (input, options) => {
    const path = String(input)
    if (path === '/api/auth/login') {
      return Response.json({
        code: 200,
        message: 'success',
        data: { accessToken: 'tok-bridge', tokenType: 'Bearer', userId: 21, displayName: '林知远', expiresAt: '2027-01-01T00:00:00Z' },
      })
    }
    if (path === '/api/auth/me') {
      return Response.json({
        code: 200,
        message: 'success',
        data: { id: 21, displayName: '林知远', email: 'lin@example.test', avatarUrl: null, systemRole: 'USER' },
      })
    }
    if (path === '/api/notifications/unread-count') {
      return Response.json({ code: 200, message: 'success', data: 0 })
    }
    if (path === '/api/v1/auth/session') {
      expect(options?.method).toBe('POST')
      expect(options?.credentials).toBe('same-origin')
      expect(new Headers(options?.headers).get('Authorization')).toBe('Bearer tok-bridge')
      sessionAttempts += 1
      if (sessionAttempts === 1) {
        return Response.json({ detail: '助手服务暂不可用' }, { status: 503 })
      }
      return Response.json({
        userId: '21',
        displayName: '林知远',
        expiresAt: '2027-01-01T00:00:00+00:00',
        csrfToken: 'csrf-1',
      })
    }
    if (path === '/api/auth/logout' || path === '/api/auth/refresh/logout') {
      return Response.json({ code: 200, message: 'success', data: null })
    }
    return Response.json({ code: 401, message: 'unauthorized', data: null }, { status: 401 })
  })
  vi.stubGlobal('fetch', fetchMock)

  const auth = useAuth()
  await auth.login({ email: 'lin@example.test', password: 'ValidPassword123!' })

  const router = createTestRouter()
  await router.push('/assistant-entry')
  await router.isReady()

  const redirected: string[] = []
  const wrapper = mount(AssistantEntryView, {
    props: { redirectToAssistant: (url: string) => redirected.push(url) },
    global: { plugins: [router] },
  })
  await flushPromises()

  expect(redirected).toEqual([])
  expect(wrapper.text()).toContain('助手服务暂不可用')

  await wrapper.get('button').trigger('click')
  await flushPromises()
  expect(redirected).toEqual(['/assistant/?from=entry'])

  sessionStorage.setItem('localhub_agent_action_refs_v1', '{"c1":["00000000-0000-4000-8000-000000000001"]}')
  await auth.logout()
  expect(sessionStorage.getItem('localhub_agent_action_refs_v1')).toBeNull()
})
