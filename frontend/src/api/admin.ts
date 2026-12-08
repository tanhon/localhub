import type {
  AdminActivityListItemResponse,
  AdminActivityQuery,
  AdminActivityResponse,
  AdminActivitySessionResponse,
  CreateActivityRequest,
  CreateActivitySessionRequest,
  PageResponse,
  UpdateActivityRequest,
  UpdateActivitySessionRequest,
} from '../types/api'
import { request, withQuery } from './client'

export function listAdminActivities(query: AdminActivityQuery = {}, signal?: AbortSignal) {
  return request<PageResponse<AdminActivityListItemResponse>>(
    withQuery('/api/admin/activities', query),
    { signal },
  )
}

export function getAdminActivity(id: number, signal?: AbortSignal) {
  return request<AdminActivityResponse>(`/api/admin/activities/${id}`, { signal })
}

export function createAdminActivity(body: CreateActivityRequest) {
  return request<AdminActivityResponse>('/api/admin/activities', { method: 'POST', body })
}

export function updateAdminActivity(id: number, body: UpdateActivityRequest) {
  return request<AdminActivityResponse>(`/api/admin/activities/${id}`, { method: 'PATCH', body })
}

export function deleteAdminActivity(id: number) {
  return request<null>(`/api/admin/activities/${id}`, { method: 'DELETE' })
}

export function publishAdminActivity(id: number) {
  return request<AdminActivityResponse>(`/api/admin/activities/${id}/publish`, { method: 'POST' })
}

export function cancelAdminActivity(id: number) {
  return request<AdminActivityResponse>(`/api/admin/activities/${id}/cancel`, { method: 'POST' })
}

export function listAdminSessions(activityId: number, signal?: AbortSignal) {
  return request<AdminActivitySessionResponse[]>(
    `/api/admin/activities/${activityId}/sessions`,
    { signal },
  )
}

export function createAdminSession(activityId: number, body: CreateActivitySessionRequest) {
  return request<AdminActivitySessionResponse>(
    `/api/admin/activities/${activityId}/sessions`,
    { method: 'POST', body },
  )
}

export function updateAdminSession(
  activityId: number,
  sessionId: number,
  body: UpdateActivitySessionRequest,
) {
  return request<AdminActivitySessionResponse>(
    `/api/admin/activities/${activityId}/sessions/${sessionId}`,
    { method: 'PUT', body },
  )
}

export function deleteAdminSession(activityId: number, sessionId: number) {
  return request<null>(`/api/admin/activities/${activityId}/sessions/${sessionId}`, { method: 'DELETE' })
}

export function cancelAdminSession(activityId: number, sessionId: number) {
  return request<AdminActivitySessionResponse>(
    `/api/admin/activities/${activityId}/sessions/${sessionId}/cancel`,
    { method: 'POST' },
  )
}
