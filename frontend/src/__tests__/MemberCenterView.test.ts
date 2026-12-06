import { flushPromises, mount } from '@vue/test-utils'
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { NotificationListItemResponse, PageResponse, ReservationListItemResponse, WaitlistListItemResponse } from '../types/api'
import MemberCenterView from '../views/MemberCenterView.vue'

const api = vi.hoisted(() => ({
  listReservations: vi.fn(),
  listWaitlists: vi.fn(),
  listNotifications: vi.fn(),
  cancelReservation: vi.fn(),
  cancelWaitlist: vi.fn(),
  markNotificationRead: vi.fn(),
}))
const { refreshUnreadCount } = vi.hoisted(() => ({ refreshUnreadCount: vi.fn() }))

vi.mock('../api/member', () => api)
vi.mock('../stores/auth', () => ({ useAuth: () => ({ refreshUnreadCount }) }))

const session = {
  activityId: 8,
  activityTitle: '周末陶艺课',
  sessionId: 45,
  venueName: '社区工作室',
  startTime: '2030-12-14T14:00:00',
  endTime: '2030-12-14T16:00:00',
}
const reservation: ReservationListItemResponse = {
  ...session, id: 23, status: 'CONFIRMED', reservedAt: '2030-12-01T10:00:00', cancelledAt: null,
}
const waitlist: WaitlistListItemResponse = {
  ...session,
  id: 61,
  status: 'WAITING',
  joinedAt: '2030-12-01T10:00:00',
  processedAt: null,
  reservationOrderId: null,
  failureReason: null,
  statusHint: '正在等待释放名额',
}
const notification: NotificationListItemResponse = {
  id: 76,
  type: 'RESERVATION_CONFIRMED',
  title: '陶艺课预约成功',
  content: '请于场次开始前到达。',
  bizType: 'RESERVATION',
  bizId: 23,
  isRead: 0,
  readAt: null,
  createdAt: '2030-12-01T10:01:00',
  occurredAt: '2030-12-01T10:00:00',
}

function page<T>(records: T[]): PageResponse<T> {
  return { records, total: records.length, totalPages: Number(records.length > 0), pageNum: 1, pageSize: 10 }
}

const mounted: { unmount: () => void }[] = []
async function openMember(path = '/me') {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/me', component: MemberCenterView },
      { path: '/', component: { template: '<div />' } },
      { path: '/activities/:id', component: { template: '<div />' } },
    ],
  })
  await router.push(path)
  const wrapper = mount(MemberCenterView, { attachTo: document.body, global: { plugins: [router] } })
  mounted.push(wrapper)
  await flushPromises()
  return { wrapper, router }
}

// jsdom exposes <dialog> without a top-layer implementation.
const patchedDialogMethods: ('showModal' | 'close')[] = []
beforeAll(() => {
  const implementations = {
    showModal(this: HTMLDialogElement) { this.setAttribute('open', '') },
    close(this: HTMLDialogElement) { this.removeAttribute('open') },
  }
  for (const key of ['showModal', 'close'] as const) {
    if (typeof HTMLDialogElement.prototype[key] === 'function') continue
    Object.defineProperty(HTMLDialogElement.prototype, key, { configurable: true, value: implementations[key] })
    patchedDialogMethods.push(key)
  }
})

afterAll(() => {
  for (const key of patchedDialogMethods) Reflect.deleteProperty(HTMLDialogElement.prototype, key)
})

beforeEach(() => {
  vi.resetAllMocks()
  api.listReservations.mockResolvedValue(page([reservation]))
  api.listWaitlists.mockResolvedValue(page([waitlist]))
  api.listNotifications.mockResolvedValue(page([notification]))
  api.cancelReservation.mockResolvedValue(undefined)
  api.cancelWaitlist.mockResolvedValue(undefined)
  api.markNotificationRead.mockResolvedValue(undefined)
  refreshUnreadCount.mockResolvedValue(undefined)
})

afterEach(() => {
  for (const wrapper of mounted.splice(0)) wrapper.unmount()
})

describe('MemberCenterView', () => {
  it('switches tabs with arrow keys and filters the current tab through its API', async () => {
    const { wrapper, router } = await openMember()
    expect(api.listReservations).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10, status: undefined }, expect.any(AbortSignal))
    expect(wrapper.text()).toContain(session.activityTitle)

    await wrapper.get('#member-tab-reservations').trigger('keydown', { key: 'ArrowRight' })
    await flushPromises()
    const waitingTab = wrapper.get('#member-tab-waitlists')
    expect(waitingTab.attributes('aria-selected')).toBe('true')
    expect(document.activeElement).toBe(waitingTab.element)
    expect(router.currentRoute.value.query.tab).toBe('waitlists')
    expect(wrapper.text()).toContain(waitlist.statusHint)

    api.listWaitlists.mockResolvedValue(page([{ ...waitlist, status: 'FAILED', failureReason: '场次已取消', statusHint: null }]))
    await wrapper.get('#member-filter-waitlists').setValue('FAILED')
    await flushPromises()
    expect(api.listWaitlists).toHaveBeenLastCalledWith({ pageNum: 1, pageSize: 10, status: 'FAILED' }, expect.any(AbortSignal))
    expect(wrapper.text()).toContain('场次已取消')

    await waitingTab.trigger('keydown', { key: 'ArrowLeft' })
    await flushPromises()
    expect(wrapper.get('#member-tab-reservations').attributes('aria-selected')).toBe('true')
  })

  it('restores focus on Escape and cancels a reservation only after confirmation', async () => {
    const { wrapper } = await openMember()
    const trigger = wrapper.get('.member-action')
    await trigger.trigger('click')
    expect(api.cancelReservation).not.toHaveBeenCalled()
    const dialog = wrapper.get('[role="dialog"]')
    expect(dialog.text()).toContain('释放')
    expect(document.activeElement?.textContent?.trim()).toBe('返回')
    dialog.element.dispatchEvent(new Event('cancel', { cancelable: true }))
    await flushPromises()
    expect(wrapper.find('[role="dialog"]').exists()).toBe(false)
    expect(document.activeElement).toBe(trigger.element)
    expect(api.cancelReservation).not.toHaveBeenCalled()

    api.listReservations.mockResolvedValue(page([{ ...reservation, status: 'CANCELLED' }]))
    await trigger.trigger('click')
    await wrapper.get('[role="dialog"] .btn--danger').trigger('click')
    await flushPromises()
    expect(api.cancelReservation).toHaveBeenCalledExactlyOnceWith(reservation.id)
    expect(api.listReservations).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('已取消预约')
    expect(wrapper.find('.member-action').exists()).toBe(false)
  })

  it('cancels the selected waitlist entry and reloads the waitlist', async () => {
    const { wrapper } = await openMember('/me?tab=waitlists')
    await wrapper.get('.member-action').trigger('click')
    expect(wrapper.get('[role="dialog"]').text()).toContain('候补队列后会失去当前顺位')
    api.listWaitlists.mockResolvedValue(page([{ ...waitlist, status: 'CANCELLED' }]))
    await wrapper.get('[role="dialog"] .btn--danger').trigger('click')
    await flushPromises()
    expect(api.cancelWaitlist).toHaveBeenCalledExactlyOnceWith(waitlist.id)
    expect(api.listWaitlists).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('已取消候补')
  })

  it('marks a notification read, refreshes the unread badge, and keeps the unread filter', async () => {
    const { wrapper } = await openMember('/me?tab=notifications')
    await wrapper.get('#member-filter-notifications').setValue('0')
    await flushPromises()
    expect(wrapper.text()).toContain(notification.title)

    api.listNotifications.mockResolvedValue(page([]))
    await wrapper.get('.member-action').trigger('click')
    await flushPromises()
    expect(api.markNotificationRead).toHaveBeenCalledExactlyOnceWith(notification.id)
    expect(refreshUnreadCount).toHaveBeenCalledTimes(1)
    expect(api.listNotifications).toHaveBeenLastCalledWith({ pageNum: 1, pageSize: 10, isRead: 0 }, expect.any(AbortSignal))
    expect(wrapper.text()).toContain('没有符合当前筛选条件的记录')
  })
})
