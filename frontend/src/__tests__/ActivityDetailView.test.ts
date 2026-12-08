import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { getActivity, listActivities } from '../api/activities'
import { ApiError } from '../api/client'
import { createReservation, createWaitlist } from '../api/member'
import type { PublicActivityDetailResponse, PublicActivitySessionResponse } from '../types/api'
import ActivityDetailView from '../views/ActivityDetailView.vue'

const auth = vi.hoisted(() => ({
  initialized: true,
  user: {} as object | null,
  bootstrap: vi.fn(),
  refreshUnreadCount: vi.fn(),
}))

vi.mock('../stores/auth', () => ({ useAuth: () => auth }))
vi.mock('../api/activities', () => ({ getActivity: vi.fn(), listActivities: vi.fn() }))
vi.mock('../api/member', () => ({ createReservation: vi.fn(), createWaitlist: vi.fn() }))
enableAutoUnmount(afterEach)

function relativeTime(minutes: number) {
  return new Date(Date.now() + minutes * 60_000).toISOString()
}

async function showDetail(overrides: Partial<PublicActivitySessionResponse> = {}) {
  const activity: PublicActivityDetailResponse = {
    id: 42,
    title: '周末手冲咖啡课',
    summary: '一起学习手冲咖啡。',
    description: '课堂会提供滤杯、咖啡豆和热水。',
    coverUrl: null,
    categoryId: 4,
    categoryName: '体验课程',
    categoryIconUrl: null,
    venueId: 3,
    venueName: '邻里活动中心',
    city: '上海',
    district: '杨浦区',
    address: '社区路 3 号',
    venueDescription: '场馆位于社区公园旁。',
    contactPhone: '021-55555555',
    publishedAt: relativeTime(-1440),
    sessions: [{
      id: 88,
      startTime: relativeTime(120),
      endTime: relativeTime(180),
      bookingStartTime: relativeTime(-60),
      bookingEndTime: relativeTime(60),
      locationDetail: '一楼集合',
      capacity: 20,
      remainingCapacity: 5,
      ...overrides,
    }],
  }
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
  await router.push('/activities/42')
  const wrapper = mount(ActivityDetailView, { global: { plugins: [router] } })
  await flushPromises()
  return { wrapper, router }
}

beforeEach(() => {
  vi.resetAllMocks()
  auth.user = {}
  vi.mocked(listActivities).mockResolvedValue({
    records: [],
    total: 0,
    totalPages: 0,
    pageNum: 1,
    pageSize: 5,
  })
})

describe('ActivityDetailView', () => {
  it('reserves an available session and updates detail and unread count', async () => {
    vi.mocked(createReservation).mockResolvedValue({
      id: 1,
      sessionId: 88,
      status: 'CONFIRMED',
      reservedAt: relativeTime(0),
      cancelledAt: null,
    })
    const { wrapper } = await showDetail()
    expect(wrapper.get('h1').text()).toBe('周末手冲咖啡课')
    expect(wrapper.text()).toContain('名额紧张 · 剩余 5 / 20')
    const action = wrapper.get('.session button')
    expect(action.text()).toBe('立即预约')

    await action.trigger('click')
    await flushPromises()

    expect(createReservation).toHaveBeenCalledExactlyOnceWith(88)
    expect(createWaitlist).not.toHaveBeenCalled()
    expect(wrapper.get('[role="status"]').text()).toContain('预约成功')
    expect(getActivity).toHaveBeenCalledTimes(2)
    expect(auth.refreshUnreadCount).toHaveBeenCalledTimes(1)
  })

  it('joins the waitlist when the session has zero remaining capacity', async () => {
    vi.mocked(createWaitlist).mockResolvedValue({
      id: 1,
      sessionId: 88,
      status: 'WAITING',
      joinedAt: relativeTime(0),
      reservationOrderId: null,
      processedAt: null,
    })
    const { wrapper } = await showDetail({ remainingCapacity: 0 })
    expect(wrapper.text()).toContain('名额已满 · 剩余 0 / 20')
    const action = wrapper.get('.session button')
    expect(action.text()).toBe('加入候补')

    await action.trigger('click')
    await flushPromises()

    expect(createWaitlist).toHaveBeenCalledExactlyOnceWith(88)
    expect(createReservation).not.toHaveBeenCalled()
    expect(wrapper.get('[role="status"]').text()).toContain('已加入候补')
  })

  it('disables booking and waitlisting before the window opens', async () => {
    const { wrapper } = await showDetail({ remainingCapacity: 0, bookingStartTime: relativeTime(30) })
    const action = wrapper.get('.session button')
    expect(action.text()).toBe('预约尚未开始')
    expect(action.attributes()).toHaveProperty('disabled')

    await action.trigger('click')

    expect(createReservation).not.toHaveBeenCalled()
    expect(createWaitlist).not.toHaveBeenCalled()
  })

  it('reports a reservation failure without sending a waitlist request', async () => {
    vi.mocked(createReservation).mockRejectedValue(new ApiError('场次名额不足', 409))
    const { wrapper } = await showDetail()

    await wrapper.get('.session button').trigger('click')
    await flushPromises()

    expect(createReservation).toHaveBeenCalledExactlyOnceWith(88)
    expect(createWaitlist).not.toHaveBeenCalled()
    expect(wrapper.get('[role="alert"]').text()).toContain('预约未成功。场次名额不足。')
    expect(getActivity).toHaveBeenCalledTimes(2)
  })

  it('preserves the activity destination when a guest starts booking', async () => {
    auth.user = null
    const { wrapper, router } = await showDetail()

    await wrapper.get('.session button').trigger('click')
    await flushPromises()

    expect(router.currentRoute.value.path).toBe('/login')
    expect(router.currentRoute.value.query).toEqual({ redirect: '/activities/42' })
    expect(createReservation).not.toHaveBeenCalled()
  })
})
