import type {
  NotificationListItemResponse, PageResponse,
  ReservationListItemResponse, ReservationResponse, ReservationStatus,
  WaitlistListItemResponse, WaitlistResponse, WaitlistStatus,
} from '../types/api'
import { request, withQuery } from './client'

interface Paging {
  pageNum?: number
  pageSize?: number
}

export function listReservations(query: Paging & { status?: ReservationStatus } = {}, signal?: AbortSignal) {
  return request<PageResponse<ReservationListItemResponse>>(withQuery('/api/reservations', query), { signal })
}

export function createReservation(sessionId: number) {
  return request<ReservationResponse>('/api/reservations', { method: 'POST', body: { sessionId } })
}

export function cancelReservation(id: number) {
  return request<ReservationResponse>(`/api/reservations/${id}/cancel`, { method: 'POST' })
}

export function listWaitlists(query: Paging & { status?: WaitlistStatus } = {}, signal?: AbortSignal) {
  return request<PageResponse<WaitlistListItemResponse>>(withQuery('/api/waitlists', query), { signal })
}

export function createWaitlist(sessionId: number) {
  return request<WaitlistResponse>('/api/waitlists', { method: 'POST', body: { sessionId } })
}

export function cancelWaitlist(id: number) {
  return request<WaitlistResponse>(`/api/waitlists/${id}/cancel`, { method: 'POST' })
}

export function listNotifications(query: Paging & { isRead?: 0 | 1 } = {}, signal?: AbortSignal) {
  return request<PageResponse<NotificationListItemResponse>>(withQuery('/api/notifications', query), { signal })
}

export function unreadCount() {
  return request<number>('/api/notifications/unread-count')
}

export function markNotificationRead(id: number) {
  return request<unknown>(`/api/notifications/${id}/read`, { method: 'POST' })
}
