import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import PaginationBar from '../components/PaginationBar.vue'
import AdminHotspotsView from '../views/AdminHotspotsView.vue'
import AdminOverviewView from '../views/AdminOverviewView.vue'
import AdminReliabilityView from '../views/AdminReliabilityView.vue'
import AdminUsersView from '../views/AdminUsersView.vue'

const auth = vi.hoisted(() => ({
  user: { id: 1, displayName: '平台管理员', systemRole: 'ADMIN' } as {
    id: number
    displayName: string
    systemRole: 'USER' | 'ORGANIZER' | 'ADMIN'
  } | null,
}))

const opsApi = vi.hoisted(() => ({
  listHotSessionIds: vi.fn(),
  listHotSessionSummaries: vi.fn(),
  getHotSessionState: vi.fn(),
  addHotSession: vi.fn(),
  removeHotSession: vi.fn(),
  pauseHotSession: vi.fn(),
  resumeHotSession: vi.fn(),
  getHotPublishBacklog: vi.fn(),
  listActivityDetailHotspots: vi.fn(),
  replaceActivityDetailHotspots: vi.fn(),
  listAdminOutboxEvents: vi.fn(),
  listAdminOutboxPublications: vi.fn(),
  getAdminOutboxEventDetail: vi.fn(),
  retryAdminOutboxEvent: vi.fn(),
  retryAdminOutboxPublication: vi.fn(),
  listAdminWaitlistFailures: vi.fn(),
  recoverAdminWaitlistFailure: vi.fn(),
  listAdminVenues: vi.fn(),
  listAdminCategories: vi.fn(),
  listAdminUsers: vi.fn(),
  updateAdminUserRole: vi.fn(),
}))

vi.mock('../stores/auth', () => ({ useAuth: () => auth }))
vi.mock('../api/adminOps', () => opsApi)

enableAutoUnmount(afterEach)

const origShowModal = HTMLDialogElement.prototype.showModal
const origClose = HTMLDialogElement.prototype.close

beforeAll(() => {
  HTMLDialogElement.prototype.showModal = function showModal() {
    this.setAttribute('open', '')
  }
  HTMLDialogElement.prototype.close = function close() {
    this.removeAttribute('open')
  }
})

afterAll(() => {
  HTMLDialogElement.prototype.showModal = origShowModal
  HTMLDialogElement.prototype.close = origClose
})

const blank = { template: '<div />' }

function makeRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: blank },
      { path: '/studio', component: blank },
      { path: '/studio/events/:id', component: blank },
      { path: '/activities/:id', component: blank },
      { path: '/admin', component: AdminOverviewView },
      { path: '/admin/venues', component: blank },
      { path: '/admin/categories', component: blank },
      { path: '/admin/hotspots', component: AdminHotspotsView },
      { path: '/admin/reliability', component: AdminReliabilityView },
      { path: '/admin/users', component: AdminUsersView },
    ],
  })
}

beforeEach(() => {
  vi.resetAllMocks()
  auth.user = { id: 1, displayName: '平台管理员', systemRole: 'ADMIN' }
  opsApi.listHotSessionIds.mockResolvedValue([6179])
  opsApi.listHotSessionSummaries.mockResolvedValue([
    {
      sessionId: 6179,
      activityId: 1808,
      activityTitle: '周六城市骑行热抢专场',
      startTime: '2026-12-12T09:00:00',
      endTime: '2026-12-12T12:00:00',
      capacity: 40,
      remainingCapacity: 12,
      sessionStatus: 'SCHEDULED',
      phase: 'READY',
      generation: 3,
      consumerFence: 7,
      processedOffset: 128,
      barrierId: null,
      barrierAfter: 0,
    },
  ])
  opsApi.listActivityDetailHotspots.mockResolvedValue([1808])
  opsApi.listAdminOutboxEvents.mockResolvedValue({
    total: 1,
    totalPages: 1,
    pageNum: 1,
    pageSize: 15,
    records: [
      {
        id: '11111111-1111-4111-8111-111111111111',
        eventType: 'ACTIVITY_CHANGED',
        dedupKey: 'chg:1',
        status: 'DEAD',
        retryCount: 5,
        lastError: 'downstream timeout',
        nextRetryAt: null,
        createdAt: '2026-12-06T08:00:00',
        updatedAt: '2026-12-06T09:00:00',
      },
    ],
  })
  opsApi.listAdminOutboxPublications.mockResolvedValue({
    total: 0,
    totalPages: 0,
    pageNum: 1,
    pageSize: 15,
    records: [],
  })
  opsApi.listAdminWaitlistFailures.mockResolvedValue({
    total: 0,
    totalPages: 0,
    pageNum: 1,
    pageSize: 15,
    records: [],
  })
  opsApi.listAdminVenues.mockResolvedValue([
    { id: 1, name: '城市艺术馆', city: '上海', district: '徐汇区', address: '滨江路 1 号', description: null, contactPhone: '021-88888888', status: 'ENABLED' },
  ])
  opsApi.listAdminCategories.mockResolvedValue([
    { id: 1, name: '城市漫步', iconUrl: null, sortOrder: 1, status: 'ENABLED' },
  ])
  opsApi.listAdminUsers.mockResolvedValue({
    total: 2,
    totalPages: 1,
    pageNum: 1,
    pageSize: 15,
    records: [
      { id: 1, email: 'admin@localhub.test', displayName: '平台管理员', systemRole: 'ADMIN', status: 'ENABLED', createdAt: '2026-12-01T08:00:00', updatedAt: '2026-12-01T08:00:00' },
      { id: 8, email: 'host@localhub.test', displayName: '陆家嘴主理人', systemRole: 'USER', status: 'ENABLED', createdAt: '2026-12-02T08:00:00', updatedAt: '2026-12-02T08:00:00' },
    ],
  })
})

describe('平台管理后台 (/admin)', () => {
  it('拦截 ORGANIZER 访问管理后台，不发起任何管理接口请求并提供创作台入口', async () => {
    auth.user = { id: 8, displayName: '陆家嘴主理人', systemRole: 'ORGANIZER' }
    const router = makeRouter()
    await router.push('/admin')
    const wrapper = mount(AdminOverviewView, { global: { plugins: [router] } })
    await flushPromises()

    expect(wrapper.text()).toContain('仅限系统管理员访问')
    expect(wrapper.find('a[href="/studio"]').exists()).toBe(true)
    expect(opsApi.listHotSessionIds).not.toHaveBeenCalled()
    expect(opsApi.listAdminOutboxEvents).not.toHaveBeenCalled()
  })

  it('在概览页汇总运行指标并高亮异常死信告警', async () => {
    const router = makeRouter()
    await router.push('/admin')
    const wrapper = mount(AdminOverviewView, { global: { plugins: [router] } })
    await flushPromises()

    expect(wrapper.text()).toContain('待处理的消息或候补死信异常')
    expect(wrapper.text()).toContain('热点抢约场次')
  })

  it('在账号角色页支持将普通用户设为主办方并保护当前管理员', async () => {
    opsApi.updateAdminUserRole.mockResolvedValue({
      id: 8,
      email: 'host@localhub.test',
      displayName: '陆家嘴主理人',
      systemRole: 'ORGANIZER',
      status: 'ENABLED',
      createdAt: '2026-12-02T08:00:00',
      updatedAt: '2026-12-06T12:00:00',
    })
    const router = makeRouter()
    await router.push('/admin/users')
    const wrapper = mount(AdminUsersView, { attachTo: document.body, global: { plugins: [router] } })
    await flushPromises()

    expect(wrapper.text()).toContain('当前登录账号')
    const promoteBtn = wrapper.findAll('button').find((b) => b.text().includes('设为主办方'))
    expect(promoteBtn).toBeTruthy()
    await promoteBtn!.trigger('click')
    await flushPromises()

    const confirmBtn = Array.from(document.body.querySelectorAll('button')).find((b) =>
      b.textContent?.includes('确认设为主办方'),
    )
    expect(confirmBtn).toBeTruthy()
    confirmBtn!.click()
    await flushPromises()

    expect(opsApi.updateAdminUserRole).toHaveBeenCalledWith(8, 'ORGANIZER')
  })

  it('在热点运维页支持暂停运行中场次并打开积压诊断', async () => {
    opsApi.pauseHotSession.mockResolvedValue({
      sessionId: 6179,
      phase: 'DRAINING',
      generation: 3,
      consumerFence: 7,
      processedOffset: 128,
      barrierId: 'b-1',
      barrierAfter: 128,
    })
    opsApi.getHotPublishBacklog.mockResolvedValue({
      sessionId: 6179,
      generation: 3,
      phase: 'READY',
      pendingCount: 0,
      oldestPendingAgeMs: null,
      oldestPendingRequestId: null,
      oldestPendingRetryAttempts: null,
      dueRetryCount: 0,
      stream: {
        streamName: 'localhub.hot.6179',
        statsStatus: 'OK',
        firstOffset: 0,
        committedOffset: 128,
        committedChunkId: 1,
        processedOffset: 128,
        offsetLag: 0,
        localConsumerActive: true,
        lastLocalProcessedOffset: 128,
        lastLocalProcessedAt: '2026-12-06T12:00:00Z',
        oldestObservedAgeMs: null,
      },
      redisSync: { pendingCount: 0, oldestRequestId: null, oldestAgeMs: null },
      request: null,
    })

    const router = makeRouter()
    await router.push('/admin/hotspots')
    const wrapper = mount(AdminHotspotsView, { attachTo: document.body, global: { plugins: [router] } })
    await flushPromises()

    expect(wrapper.text()).toContain('周六城市骑行热抢专场')
    const diagBtn = wrapper.findAll('button').find((b) => b.text().includes('积压诊断'))
    await diagBtn!.trigger('click')
    await flushPromises()
    expect(opsApi.getHotPublishBacklog).toHaveBeenCalledWith(6179, undefined)
    expect(wrapper.text()).toContain('localhub.hot.6179')
  })

  it('在消息可靠性页打开人工重试弹窗时自动生成 UUID 并携带理由提交', async () => {
    opsApi.retryAdminOutboxEvent.mockResolvedValue(null)
    const router = makeRouter()
    await router.push('/admin/reliability')
    const wrapper = mount(AdminReliabilityView, { attachTo: document.body, global: { plugins: [router] } })
    await flushPromises()

    const retryBtn = wrapper.findAll('button').find((b) => b.text().includes('人工重试'))
    expect(retryBtn).toBeTruthy()
    await retryBtn!.trigger('click')
    await flushPromises()

    const preset = wrapper.find('.preset-pill')
    await preset.trigger('click')
    await wrapper.find('.admin-form').trigger('submit.prevent')
    await flushPromises()

    expect(opsApi.retryAdminOutboxEvent).toHaveBeenCalledTimes(1)
    const [eventId, payload] = opsApi.retryAdminOutboxEvent.mock.calls[0]
    expect(eventId).toBe('11111111-1111-4111-8111-111111111111')
    expect(payload.requestId).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/)
    expect(payload.reason.length).toBeGreaterThan(0)
  })

  it('在候补消费死信存在 eventId 为空或事件已完成时正常渲染并禁用无需恢复操作', async () => {
    opsApi.listAdminWaitlistFailures.mockResolvedValue({
      total: 4,
      totalPages: 1,
      pageNum: 1,
      pageSize: 15,
      records: [
        {
          id: 'k-1',
          eventId: '22222222-2222-4222-8222-222222222222',
          sourceQueue: 'localhub.waitlist.allocate',
          failureCode: 'DATABASE_LOCK',
          exceptionType: 'CannotAcquireLockException',
          brokerReason: 'delivery_limit',
          deadLetteredAt: '2026-12-06T09:00:00',
          eventStatus: 'PENDING',
          publishStatus: 'CONFIRMED',
        },
        {
          id: 'k-2',
          eventId: null,
          sourceQueue: 'localhub.waitlist.allocate',
          failureCode: 'INVALID_EVENT_ID',
          exceptionType: 'IllegalArgumentException',
          brokerReason: 'rejected',
          deadLetteredAt: '2026-12-06T08:30:00',
          eventStatus: null,
          publishStatus: null,
        },
        {
          id: 'k-3',
          eventId: '33333333-3333-4333-8333-333333333333',
          sourceQueue: 'localhub.waitlist.allocate',
          failureCode: 'SESSION_MISMATCH',
          exceptionType: 'InvalidWaitlistAllocationMessageException',
          brokerReason: 'rejected',
          deadLetteredAt: '2026-12-06T08:00:00',
          eventStatus: 'PENDING',
          publishStatus: 'CONFIRMED',
        },
        {
          id: 'k-4',
          eventId: '44444444-4444-4444-8444-444444444444',
          sourceQueue: 'localhub.waitlist.allocate',
          failureCode: 'DATABASE_LOCK',
          exceptionType: 'CannotAcquireLockException',
          brokerReason: 'delivery_limit',
          deadLetteredAt: '2026-12-06T07:30:00',
          eventStatus: 'DONE',
          publishStatus: 'CONFIRMED',
        },
      ],
    })
    opsApi.getAdminOutboxEventDetail.mockResolvedValue({
      id: '44444444-4444-4444-8444-444444444444',
      eventType: 'WAITLIST_CAPACITY_AVAILABLE',
      dedupKey: 'wl:4',
      sessionId: 6179,
      status: 'DONE',
      retryCount: 0,
      lastError: null,
      nextRetryAt: null,
      processedAt: '2026-12-06T07:35:00',
      publishStatus: 'CONFIRMED',
      publishAttemptCount: 1,
      publishLastError: null,
      nextPublishAt: null,
      createdAt: '2026-12-06T07:20:00',
      updatedAt: '2026-12-06T07:35:00',
    })
    const router = makeRouter()
    await router.push('/admin/reliability')
    const wrapper = mount(AdminReliabilityView, { global: { plugins: [router] } })
    await flushPromises()

    const waitlistTab = wrapper.findAll('[role="tab"]').find((b) => b.text().includes('候补消费死信'))
    expect(waitlistTab).toBeTruthy()
    await waitlistTab!.trigger('click')
    await flushPromises()

    expect(wrapper.text()).not.toContain('正在加载事件列表')
    expect(wrapper.text()).toContain('未识别')
    expect(wrapper.text()).toContain('无法关联事件')
    const recoverBtn = wrapper.findAll('button').find((b) => b.text().trim() === '复核恢复')
    const doneBtn = wrapper.findAll('button').find((b) => b.text().trim() === '无需恢复')
    const unrecBtn = wrapper.findAll('button').find((b) => b.text().trim() === '不可恢复')
    expect(recoverBtn?.attributes('disabled')).toBeUndefined()
    expect(doneBtn?.attributes('disabled')).toBeDefined()
    expect(unrecBtn?.attributes('disabled')).toBeDefined()

    const rows = wrapper.findAll('tbody tr')
    const doneDetailBtn = rows[3].findAll('button').find((b) => b.text().trim() === '详情')
    await doneDetailBtn!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('该事件已完成业务处理，无需再次重试或执行消费死信恢复')
  })

  it('分页条支持一键跳转首页、末页及输入页码跳转（含越界钳制）', async () => {
    const wrapper = mount(PaginationBar, { props: { page: 5, totalPages: 20 } })

    await wrapper.find('button[aria-label="首页"]').trigger('click')
    await wrapper.find('button[aria-label="末页"]').trigger('click')

    const input = wrapper.find('input[aria-label="跳转页码"]')
    await input.setValue('12')
    await wrapper.find('form').trigger('submit.prevent')

    await input.setValue('999')
    await wrapper.find('form').trigger('submit.prevent')

    await input.setValue('abc')
    await wrapper.find('form').trigger('submit.prevent')

    expect(wrapper.emitted('change')).toEqual([[1], [20], [12], [20]])
  })
})
