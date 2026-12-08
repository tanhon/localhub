import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import type {
  AdminActivityListItemResponse,
  AdminActivityResponse,
  AdminActivitySessionResponse,
} from '../types/api'
import { toDateTimeInput, toLocalDateTimePayload } from '../utils/studio'
import StudioEditorView from '../views/StudioEditorView.vue'
import StudioEventsView from '../views/StudioEventsView.vue'

const auth = vi.hoisted(() => ({
  user: { id: 1, displayName: '管理员', systemRole: 'ADMIN' } as {
    id: number
    displayName: string
    systemRole: string
  } | null,
}))

const adminApi = vi.hoisted(() => ({
  listAdminActivities: vi.fn(),
  getAdminActivity: vi.fn(),
  createAdminActivity: vi.fn(),
  updateAdminActivity: vi.fn(),
  deleteAdminActivity: vi.fn(),
  publishAdminActivity: vi.fn(),
  cancelAdminActivity: vi.fn(),
  listAdminSessions: vi.fn(),
  createAdminSession: vi.fn(),
  updateAdminSession: vi.fn(),
  deleteAdminSession: vi.fn(),
  cancelAdminSession: vi.fn(),
}))

const publicApi = vi.hoisted(() => ({
  listCategories: vi.fn(),
  listVenues: vi.fn(),
}))

vi.mock('../stores/auth', () => ({ useAuth: () => auth }))
vi.mock('../api/admin', () => adminApi)
vi.mock('../api/activities', () => publicApi)
enableAutoUnmount(afterEach)

const patchedDialogMethods: ('showModal' | 'close')[] = []
beforeAll(() => {
  const impl = {
    showModal(this: HTMLDialogElement) { this.setAttribute('open', '') },
    close(this: HTMLDialogElement) { this.removeAttribute('open') },
  }
  for (const key of ['showModal', 'close'] as const) {
    if (typeof HTMLDialogElement.prototype[key] === 'function') continue
    Object.defineProperty(HTMLDialogElement.prototype, key, { configurable: true, value: impl[key] })
    patchedDialogMethods.push(key)
  }
})
afterAll(() => {
  for (const key of patchedDialogMethods) Reflect.deleteProperty(HTMLDialogElement.prototype, key)
})

const draftItem: AdminActivityListItemResponse = {
  id: 50,
  categoryId: 4,
  categoryName: '球类运动',
  venueId: 2,
  venueName: '滨江体育馆',
  creatorId: 1,
  title: '周末羽毛球双打',
  summary: '轻松热身局',
  coverUrl: null,
  status: 'DRAFT',
  publishedAt: null,
  createdAt: '2030-05-01T10:00:00',
  updatedAt: '2030-05-01T10:00:00',
}

const createdActivity: AdminActivityResponse = {
  id: 50,
  categoryId: 4,
  venueId: 2,
  creatorId: 1,
  title: '周末羽毛球双打',
  summary: '轻松热身局',
  description: '自带球拍，现场提供羽毛球。',
  coverUrl: null,
  status: 'DRAFT',
  publishedAt: null,
  createdAt: '2030-05-01T10:00:00',
  updatedAt: '2030-05-01T10:00:00',
}

const sessionItem: AdminActivitySessionResponse = {
  id: 700,
  activityId: 50,
  startTime: '2030-06-01T14:00:00',
  endTime: '2030-06-01T16:00:00',
  bookingStartTime: '2030-05-20T09:00:00',
  bookingEndTime: '2030-06-01T12:00:00',
  locationDetail: 'A 馆 3 号场地',
  capacity: 16,
  remainingCapacity: 16,
  status: 'SCHEDULED',
  createdAt: '2030-05-01T10:05:00',
  updatedAt: '2030-05-01T10:05:00',
}

function makeRouter() {
  const blank = { template: '<div />' }
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: blank },
      { path: '/me', component: blank },
      { path: '/activities/:id', component: blank },
      { path: '/studio', component: StudioEventsView },
      { path: '/studio/new', component: StudioEditorView },
      { path: '/studio/events/:id', component: StudioEditorView },
      { path: '/admin', component: blank },
    ],
  })
}

beforeEach(() => {
  vi.resetAllMocks()
  auth.user = { id: 1, displayName: '管理员', systemRole: 'ADMIN' }
  publicApi.listCategories.mockResolvedValue([{ id: 4, name: '球类运动', iconUrl: null, sortOrder: 10 }])
  publicApi.listVenues.mockResolvedValue([
    { id: 2, name: '滨江体育馆', city: '上海', district: '浦东新区', address: '滨江大道 9 号', description: null, contactPhone: null },
  ])
  adminApi.listAdminActivities.mockResolvedValue({
    records: [draftItem],
    total: 1,
    totalPages: 1,
    pageNum: 1,
    pageSize: 10,
  })
  adminApi.getAdminActivity.mockResolvedValue(createdActivity)
  adminApi.listAdminSessions.mockResolvedValue([])
})

describe('Studio utilities & Admin Creator workflow', () => {
  it('normalizes datetime-local values to LocalDateTime seconds format', () => {
    expect(toDateTimeInput('2030-06-01T14:00:00')).toBe('2030-06-01T14:00')
    expect(toLocalDateTimePayload('2030-06-01T14:00')).toBe('2030-06-01T14:00:00')
    expect(toLocalDateTimePayload('2030-06-01T14:00:30')).toBe('2030-06-01T14:00:30')
  })

  it('blocks non-admin members with a friendly permission gate and sends zero admin calls', async () => {
    auth.user = { id: 2, displayName: '普通会员', systemRole: 'USER' }
    const router = makeRouter()
    await router.push('/studio')
    const wrapper = mount(StudioEventsView, { global: { plugins: [router] } })
    await flushPromises()

    expect(wrapper.text()).toContain('仅限活动主办方访问')
    expect(adminApi.listAdminActivities).not.toHaveBeenCalled()
  })

  it('allows ORGANIZER to access studio list without platform admin rail link', async () => {
    auth.user = { id: 9, displayName: '城市主理人', systemRole: 'ORGANIZER' }
    const router = makeRouter()
    await router.push('/studio')
    const wrapper = mount(StudioEventsView, { global: { plugins: [router] } })
    await flushPromises()

    expect(wrapper.text()).toContain('周末羽毛球双打')
    expect(wrapper.find('a[href="/admin"]').exists()).toBe(false)
    expect(adminApi.listAdminActivities).toHaveBeenCalledTimes(1)
  })

  it('lists activities, filters by status, and deletes a draft after confirmation', async () => {
    adminApi.deleteAdminActivity.mockResolvedValue(null)
    const router = makeRouter()
    await router.push('/studio')
    const wrapper = mount(StudioEventsView, { attachTo: document.body, global: { plugins: [router] } })
    await flushPromises()

    expect(wrapper.text()).toContain('周末羽毛球双打')
    const draftTab = wrapper.findAll('.status-pill').find((b) => b.text() === '草稿')
    await draftTab!.trigger('click')
    await flushPromises()
    expect(adminApi.listAdminActivities).toHaveBeenLastCalledWith(
      { keyword: undefined, status: 'DRAFT', pageNum: 1, pageSize: 10 },
      expect.any(AbortSignal),
    )

    const delBtn = wrapper.findAll('button').find((b) => b.text() === '删除草稿')
    await delBtn!.trigger('click')
    expect(adminApi.deleteAdminActivity).not.toHaveBeenCalled()
    await wrapper.get('[role="dialog"] .btn--danger').trigger('click')
    await flushPromises()
    expect(adminApi.deleteAdminActivity).toHaveBeenCalledExactlyOnceWith(50)
  })

  it('completes the 3-step create -> add session -> publish workflow', async () => {
    adminApi.createAdminActivity.mockResolvedValue(createdActivity)
    adminApi.createAdminSession.mockResolvedValue(sessionItem)
    adminApi.listAdminSessions.mockResolvedValueOnce([sessionItem])
    adminApi.publishAdminActivity.mockResolvedValue({ ...createdActivity, status: 'PUBLISHED', publishedAt: '2030-05-01T10:10:00' })

    const router = makeRouter()
    await router.push('/studio/new')
    const wrapper = mount(StudioEditorView, { global: { plugins: [router] } })
    await flushPromises()

    await wrapper.get('input[placeholder*="羽毛球"]').setValue('周末羽毛球双打')
    await wrapper.get('input[placeholder*="亮点"]').setValue('轻松热身局')
    await wrapper.get('textarea').setValue('自带球拍，现场提供羽毛球。')
    await wrapper.get('#studio-details-form').trigger('submit')
    await flushPromises()

    expect(adminApi.createAdminActivity).toHaveBeenCalledWith({
      categoryId: 4,
      venueId: 2,
      title: '周末羽毛球双打',
      summary: '轻松热身局',
      description: '自带球拍，现场提供羽毛球。',
      coverUrl: null,
    })
    expect(router.currentRoute.value.path).toBe('/studio/events/50')
    expect(wrapper.text()).toContain('场次与名额排期')

    const addBtn = wrapper.findAll('.sessions-step button').find((b) => b.text().includes('添加场次'))
    await addBtn!.trigger('click')
    await flushPromises()
    const dtInputs = wrapper.findAll('input[type="datetime-local"]')
    await dtInputs[0]!.setValue('2030-06-01T14:00')
    await dtInputs[1]!.setValue('2030-06-01T16:00')
    await dtInputs[2]!.setValue('2030-05-20T09:00')
    await dtInputs[3]!.setValue('2030-06-01T12:00')
    await wrapper.get('input[type="number"]').setValue('16')
    await wrapper.get('.session-form').trigger('submit')
    await flushPromises()

    expect(adminApi.createAdminSession).toHaveBeenCalledWith(50, {
      startTime: '2030-06-01T14:00:00',
      endTime: '2030-06-01T16:00:00',
      bookingStartTime: '2030-05-20T09:00:00',
      bookingEndTime: '2030-06-01T12:00:00',
      locationDetail: null,
      capacity: 16,
    })

    const nextStepBtn = wrapper.findAll('button').find((b) => b.text().includes('下一步：确认发布'))
    await nextStepBtn!.trigger('click')
    await flushPromises()

    const publishBtn = wrapper.findAll('.publish-actions button').find((b) => b.text().includes('立即发布活动'))
    await publishBtn!.trigger('click')
    await flushPromises()
    expect(adminApi.publishAdminActivity).toHaveBeenCalledExactlyOnceWith(50)
    expect(wrapper.text()).toContain('活动已正式发布上线')
  })
})
