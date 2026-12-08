import { request, withQuery } from './client'
import type { AppUserStatus, PageResponse, SystemRole } from '../types/api'

export type ResourceStatus = 'ENABLED' | 'DISABLED'

export interface AdminVenueResponse {
  id: number
  name: string
  city: string
  district: string | null
  address: string
  description: string | null
  contactPhone: string | null
  status: ResourceStatus
}

export interface UpsertVenueRequest {
  name: string
  city: string
  district: string | null
  address: string
  description: string | null
  contactPhone: string
}

export interface AdminCategoryResponse {
  id: number
  name: string
  iconUrl: string | null
  sortOrder: number
  status: ResourceStatus
}

export interface UpsertCategoryRequest {
  name: string
  iconUrl: string | null
  sortOrder: number
}

export interface AdminUserListItemResponse {
  id: number
  email: string
  displayName: string
  systemRole: SystemRole
  status: AppUserStatus
  createdAt: string
  updatedAt: string
}

export interface AdminUserQuery {
  keyword?: string
  role?: SystemRole | ''
  pageNum?: number
  pageSize?: number
}

export type HotSessionPhase =
  | 'PENDING'
  | 'INITIALIZING'
  | 'READY'
  | 'DRAINING'
  | 'PAUSED'
  | 'RECOVERY_DRAINING'
  | 'RECOVERED'
  | 'REMOVAL_DRAINING'
  | 'DISABLING'
  | 'DISABLED'
  | 'RETIRING'
  | 'RETIRED'

export interface HotState {
  sessionId: number
  phase: HotSessionPhase
  generation: number
  consumerFence: number
  processedOffset: number
  barrierId: string | null
  barrierAfter: number
}

export interface AdminHotSessionSummary {
  sessionId: number
  activityId: number | null
  activityTitle: string | null
  startTime: string | null
  endTime: string | null
  capacity: number | null
  remainingCapacity: number | null
  sessionStatus: string | null
  phase: HotSessionPhase
  generation: number
  consumerFence: number
  processedOffset: number
  barrierId: string | null
  barrierAfter: number
}

export interface HotPublishBacklog {
  sessionId: number
  generation: number
  phase: string
  pendingCount: number | null
  oldestPendingAgeMs: number | null
  oldestPendingRequestId: string | null
  oldestPendingRetryAttempts: number | null
  dueRetryCount: number | null
  stream: {
    streamName: string
    statsStatus: string
    firstOffset: number | null
    committedOffset: number | null
    committedChunkId: number | null
    processedOffset: number
    offsetLag: number | null
    localConsumerActive: boolean
    lastLocalProcessedOffset: number | null
    lastLocalProcessedAt: string | null
    oldestObservedAgeMs: number | null
  } | null
  redisSync: {
    pendingCount: number
    oldestRequestId: string | null
    oldestAgeMs: number | null
  } | null
  request: {
    requestId: string
    stage: string
    result: string | null
    reason: string | null
    streamOffset: number | null
    stageAgeMs: number | null
  } | null
}

export type OutboxEventStatus = 'PENDING' | 'DONE' | 'DEAD'
export type OutboxPublishStatus = 'READY' | 'PUBLISHING' | 'CONFIRMED' | 'DEAD'

export interface AdminOutboxEventResponse {
  id: string
  eventType: string
  dedupKey: string
  status: OutboxEventStatus
  retryCount: number
  lastError: string | null
  nextRetryAt: string | null
  createdAt: string
  updatedAt: string
}

export interface AdminOutboxPublicationResponse {
  id: string
  eventType: string
  publishStatus: OutboxPublishStatus
  publishAttemptCount: number
  publishLastError: string | null
  nextPublishAt: string | null
  updatedAt: string
}

export interface AdminOutboxEventDetailResponse {
  id: string
  eventType: string
  dedupKey: string
  sessionId: number | null
  status: OutboxEventStatus
  retryCount: number
  lastError: string | null
  nextRetryAt: string | null
  processedAt: string | null
  publishStatus: OutboxPublishStatus | null
  publishAttemptCount: number | null
  publishLastError: string | null
  nextPublishAt: string | null
  createdAt: string
  updatedAt: string
}

export interface AdminWaitlistFailureResponse {
  id: string
  eventId: string | null
  sourceQueue: string | null
  failureCode: string
  exceptionType: string | null
  brokerReason: string | null
  deadLetteredAt: string
  eventStatus?: OutboxEventStatus | null
  publishStatus?: OutboxPublishStatus | null
}

export interface RetryOutboxEventRequest {
  requestId: string
  reason: string
}

export function listAdminVenues(
  query: { keyword?: string; city?: string; status?: ResourceStatus | '' } = {},
  signal?: AbortSignal,
) {
  return request<AdminVenueResponse[]>(withQuery('/api/admin/venues', query), { signal })
}

export function createAdminVenue(body: UpsertVenueRequest) {
  return request<AdminVenueResponse>('/api/admin/venues', { method: 'POST', body })
}

export function updateAdminVenue(id: number, body: UpsertVenueRequest) {
  return request<AdminVenueResponse>(`/api/admin/venues/${id}`, { method: 'PUT', body })
}

export function disableAdminVenue(id: number) {
  return request<null>(`/api/admin/venues/${id}`, { method: 'DELETE' })
}

export function listAdminCategories(
  query: { keyword?: string; status?: ResourceStatus | '' } = {},
  signal?: AbortSignal,
) {
  return request<AdminCategoryResponse[]>(withQuery('/api/admin/categories', query), { signal })
}

export function createAdminCategory(body: UpsertCategoryRequest) {
  return request<AdminCategoryResponse>('/api/admin/categories', { method: 'POST', body })
}

export function updateAdminCategory(id: number, body: UpsertCategoryRequest) {
  return request<AdminCategoryResponse>(`/api/admin/categories/${id}`, { method: 'PUT', body })
}

export function disableAdminCategory(id: number) {
  return request<null>(`/api/admin/categories/${id}`, { method: 'DELETE' })
}

export function listAdminUsers(query: AdminUserQuery = {}, signal?: AbortSignal) {
  return request<PageResponse<AdminUserListItemResponse>>(
    withQuery('/api/admin/users', query as Record<string, string | number | boolean | null | undefined>),
    { signal },
  )
}

export function updateAdminUserRole(id: number, role: 'USER' | 'ORGANIZER') {
  return request<AdminUserListItemResponse>(`/api/admin/users/${id}/role`, {
    method: 'PATCH',
    body: { role },
  })
}

export function listHotSessionIds(signal?: AbortSignal) {
  return request<number[]>('/api/admin/hot-sessions', { signal })
}

export function listHotSessionSummaries(signal?: AbortSignal) {
  return request<AdminHotSessionSummary[]>('/api/admin/hot-sessions/summaries', { signal })
}

export function getHotSessionState(sessionId: number, signal?: AbortSignal) {
  return request<HotState>(`/api/admin/hot-sessions/${sessionId}`, { signal })
}

export function addHotSession(sessionId: number) {
  return request<HotState>(`/api/admin/hot-sessions/${sessionId}`, { method: 'PUT' })
}

export function removeHotSession(sessionId: number) {
  return request<HotState>(`/api/admin/hot-sessions/${sessionId}`, { method: 'DELETE' })
}

export function pauseHotSession(sessionId: number) {
  return request<HotState>(`/api/admin/hot-sessions/${sessionId}/pause`, { method: 'POST' })
}

export function resumeHotSession(sessionId: number) {
  return request<HotState>(`/api/admin/hot-sessions/${sessionId}/resume`, { method: 'POST' })
}

export function getHotPublishBacklog(sessionId: number, requestId?: string, signal?: AbortSignal) {
  return request<HotPublishBacklog>(
    withQuery(`/api/admin/hot-sessions/${sessionId}/publish-backlog`, { requestId }),
    { signal },
  )
}

export function listActivityDetailHotspots(signal?: AbortSignal) {
  return request<number[]>('/api/admin/activity-detail-hotspots', { signal })
}

export function replaceActivityDetailHotspots(activityIds: number[]) {
  return request<number[]>('/api/admin/activity-detail-hotspots', {
    method: 'PUT',
    body: { activityIds },
  })
}

export function listAdminOutboxEvents(
  query: { status?: OutboxEventStatus; pageNum?: number; pageSize?: number } = {},
  signal?: AbortSignal,
) {
  return request<PageResponse<AdminOutboxEventResponse>>(withQuery('/api/admin/outbox-events', query), { signal })
}

export function listAdminOutboxPublications(
  query: { publishStatus?: OutboxPublishStatus; pageNum?: number; pageSize?: number } = {},
  signal?: AbortSignal,
) {
  return request<PageResponse<AdminOutboxPublicationResponse>>(
    withQuery('/api/admin/outbox-events/publications', query),
    { signal },
  )
}

export function getAdminOutboxEventDetail(eventId: string, signal?: AbortSignal) {
  return request<AdminOutboxEventDetailResponse>(`/api/admin/outbox-events/${eventId}`, { signal })
}

export function retryAdminOutboxEvent(eventId: string, body: RetryOutboxEventRequest) {
  return request<null>(`/api/admin/outbox-events/${eventId}/retry`, { method: 'POST', body })
}

export function retryAdminOutboxPublication(eventId: string, body: RetryOutboxEventRequest) {
  return request<null>(`/api/admin/outbox-events/publications/${eventId}/retry`, { method: 'POST', body })
}

export function listAdminWaitlistFailures(
  query: { eventId?: string; pageNum?: number; pageSize?: number } = {},
  signal?: AbortSignal,
) {
  return request<PageResponse<AdminWaitlistFailureResponse>>(withQuery('/api/admin/waitlist-failures', query), {
    signal,
  })
}

export function recoverAdminWaitlistFailure(eventId: string, body: RetryOutboxEventRequest) {
  return request<null>(`/api/admin/waitlist-failures/${eventId}/recover`, { method: 'POST', body })
}
