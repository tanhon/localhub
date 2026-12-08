import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { getActivity, listActivities } from '../api/activities'
import { ApiError } from '../api/client'
import { queryHotCommand, submitHotCommand } from '../api/hotReservation'
import { createReservation, createWaitlist } from '../api/member'
import type { PublicActivityDetailResponse, PublicActivitySessionResponse } from '../types/api'
import {
  executeHotCommand,
  listPendingHotCommands,
  recheckHotCommand,
} from '../utils/hotCommands'
import ActivityDetailView from '../views/ActivityDetailView.vue'

const auth = vi.hoisted(() => ({
  initialized: true,
  user: { id: 7, email: 'u@example.com', displayName: '测试用户', avatarUrl: null, systemRole: 'USER' } as {
    id: number
    email: string
    displayName: string
    avatarUrl: string | null
    systemRole: 'USER' | 'ADMIN'
  } | null,
  bootstrap: vi.fn(),
  refreshUnreadCount: vi.fn(),
}))

vi.mock('../stores/auth', () => ({ useAuth: () => auth }))
vi.mock('../api/activities', () => ({ getActivity: vi.fn(), listActivities: vi.fn() }))
vi.mock('../api/member', () => ({ createReservation: vi.fn(), createWaitlist: vi.fn() }))
vi.mock('../api/hotReservation', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api/hotReservation')>(),
  submitHotCommand: vi.fn(),
  queryHotCommand: vi.fn(),
}))
enableAutoUnmount(afterEach)

function relativeTime(minutes: number) {
  return new Date(Date.now() + minutes * 60_000).toISOString()
}

async function mountDetail(
  sessionOverrides: Partial<PublicActivitySessionResponse> = {},
  siblingOverrides?: Partial<PublicActivitySessionResponse>,
) {
  const activity: PublicActivityDetailResponse = {
    id: 99,
    title: '热门城市夜跑专场',
    summary: '夜跑打卡活动',
    description: '滨江环线 5 公里。',
    coverUrl: null,
    categoryId: 2,
    categoryName: '社区运动',
    categoryIconUrl: null,
    venueId: 1,
    venueName: '滨江运动公园',
    city: '上海',
    district: '徐汇区',
    address: '滨江大道 1 号',
    venueDescription: null,
    contactPhone: null,
    publishedAt: relativeTime(-1440),
    sessions: [{
      id: 501,
      startTime: relativeTime(120),
      endTime: relativeTime(180),
      bookingStartTime: relativeTime(-60),
      bookingEndTime: relativeTime(60),
      locationDetail: '南门广场',
      capacity: 30,
      remainingCapacity: 3,
      hotMode: true,
      hotPaused: false,
      ...sessionOverrides,
    }],
  }
  if (siblingOverrides) activity.sessions.push({ ...activity.sessions[0]!, ...siblingOverrides })
  vi.mocked(getActivity).mockResolvedValue(activity)
  const blank = { render: () => null }
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: blank },
      { path: '/events', component: blank },
      { path: '/activities/:id', component: ActivityDetailView },
      { path: '/help', component: blank },
      { path: '/login', component: blank },
      { path: '/me', component: blank },
    ],
  })
  await router.push('/activities/99')
  const wrapper = mount(ActivityDetailView, { global: { plugins: [router] } })
  await flushPromises()
  return { wrapper, router }
}

beforeEach(() => {
  vi.resetAllMocks()
  window.localStorage.clear()
  auth.user = { id: 7, email: 'u@example.com', displayName: '测试用户', avatarUrl: null, systemRole: 'USER' }
  vi.mocked(listActivities).mockResolvedValue({
    records: [],
    total: 0,
    totalPages: 0,
    pageNum: 1,
    pageSize: 5,
  })
})

afterEach(() => vi.unstubAllGlobals())

describe('hotCommands engine & ActivityDetailView hot booking', () => {
  it('reserves the ordinary sibling and keeps a rejected hotspot available to retry', async () => {
    const api = await vi.importActual<typeof import('../api/hotReservation')>('../api/hotReservation')
    vi.mocked(submitHotCommand).mockImplementationOnce(api.submitHotCommand)
    vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(
      Response.json({ code: 503, message: '热点入口未启用', data: null }, { status: 503 }),
    ))
    const { wrapper } = await mountDetail({}, { id: 502, hotMode: false })
    const [hot, ordinary] = wrapper.findAll('.session button')

    await hot!.trigger('click')
    await flushPromises()
    expect(wrapper.get('.session-notice').text()).toContain('热点入口未启用')
    expect(wrapper.text()).not.toContain('重新查询结果')
    expect(listPendingHotCommands(7)).toHaveLength(0)

    await ordinary!.trigger('click')
    await flushPromises()
    expect(createReservation).toHaveBeenCalledExactlyOnceWith(502)
    expect(submitHotCommand).toHaveBeenCalledTimes(1)
    expect(wrapper.get('.session-notice').text()).toContain('预约成功')
  })

  it('reuses the exact same requestId when recovering from 503 UNKNOWN', async () => {
    vi.mocked(submitHotCommand).mockImplementationOnce(async (_sid, payload) => ({
      requestId: payload.requestId,
      status: 'UNKNOWN',
      businessId: null,
      reason: '受理结果待确认',
    }))

    const first = await executeHotCommand(
      { userId: 7, sessionId: 501, type: 'RESERVE' },
      { pollDelaysMs: [1] },
    )
    expect(first.outcome).toBe('PENDING_CONFIRM')
    const saved = listPendingHotCommands(7)
    expect(saved).toHaveLength(1)
    expect(saved[0]!.requestId).toBe(first.requestId)

    vi.mocked(queryHotCommand).mockResolvedValueOnce({
      requestId: first.requestId,
      status: 'UNKNOWN',
      businessId: null,
      reason: null,
    })
    vi.mocked(submitHotCommand).mockResolvedValueOnce({
      requestId: first.requestId,
      status: 'SUCCEEDED',
      businessId: 8801,
      reason: null,
    })

    const recovered = await recheckHotCommand(saved[0]!, { pollDelaysMs: [1] })
    expect(recovered.outcome).toBe('SUCCEEDED')
    expect(submitHotCommand).toHaveBeenLastCalledWith(
      501,
      { requestId: first.requestId, type: 'RESERVE', targetId: null },
      undefined,
    )
    expect(listPendingHotCommands(7)).toHaveLength(0)
  })

  it('submits hot RESERVE command, polls ACCEPTED to SUCCEEDED, and skips sync reservation API', async () => {
    vi.mocked(submitHotCommand).mockImplementationOnce(async (_sid, payload) => ({
      requestId: payload.requestId,
      status: 'ACCEPTED',
      businessId: null,
      reason: null,
    }))
    vi.mocked(queryHotCommand).mockImplementationOnce(async (_sid, reqId) => ({
      requestId: reqId,
      status: 'SUCCEEDED',
      businessId: 9001,
      reason: null,
    }))

    const { wrapper } = await mountDetail({ hotMode: true, hotPaused: false })
    await wrapper.get('.session button').trigger('click')
    await new Promise((r) => setTimeout(r, 260))
    await flushPromises()

    expect(createReservation).not.toHaveBeenCalled()
    expect(submitHotCommand).toHaveBeenCalledTimes(1)
    expect(queryHotCommand).toHaveBeenCalledTimes(1)
    expect(wrapper.get('.session-notice').text()).toContain('预约成功')
  })

  it('offers one-click waitlist fallback when concurrent hot RESERVE fails as sold out', async () => {
    vi.mocked(submitHotCommand)
      .mockImplementationOnce(async (_sid, payload) => ({
        requestId: payload.requestId,
        status: 'FAILED',
        businessId: null,
        reason: '当前场次名额已满',
      }))
      .mockImplementationOnce(async (_sid, payload) => ({
        requestId: payload.requestId,
        status: 'SUCCEEDED',
        businessId: 9102,
        reason: null,
      }))

    const { wrapper } = await mountDetail({ hotMode: true, remainingCapacity: 2 })
    await wrapper.get('.session button').trigger('click')
    await flushPromises()

    expect(wrapper.get('.session-notice').text()).toContain('名额刚刚约满')
    const waitlistBtn = wrapper.get('.session-notice__cta')
    expect(waitlistBtn.text()).toBe('一键加入候补')

    await waitlistBtn.trigger('click')
    await flushPromises()

    expect(submitHotCommand).toHaveBeenCalledTimes(2)
    expect(vi.mocked(submitHotCommand).mock.calls[1]![1].type).toBe('JOIN_WAITLIST')
    expect(wrapper.get('.session-notice').text()).toContain('已加入候补')
  })

  it('disables booking calmly when hot session is paused by admin', async () => {
    const { wrapper } = await mountDetail({ hotMode: true, hotPaused: true })
    const btn = wrapper.get('.session button')
    expect(btn.attributes('disabled')).toBeDefined()
    expect(btn.text()).toBe('场次信息调整中，暂不可预约')
  })

  it('auto-falls back to hot command when sync booking hits 409 hot-mode conflict', async () => {
    vi.mocked(createReservation).mockRejectedValueOnce(
      new ApiError('该场次已启用热点模式，请使用热点申请接口', 409),
    )
    vi.mocked(submitHotCommand).mockImplementationOnce(async (_sid, payload) => ({
      requestId: payload.requestId,
      status: 'SUCCEEDED',
      businessId: 9203,
      reason: null,
    }))

    const { wrapper } = await mountDetail({ hotMode: false })
    await wrapper.get('.session button').trigger('click')
    await flushPromises()

    expect(createReservation).toHaveBeenCalledTimes(1)
    expect(submitHotCommand).toHaveBeenCalledTimes(1)
    expect(wrapper.get('.session-notice').text()).toContain('预约成功')
  })
})
