import type {
  ActivityCategoryResponse, ActivityQuery, PageResponse,
  PublicActivityDetailResponse, PublicActivityListItemResponse, VenueResponse,
} from '../types/api'
import { request, withQuery } from './client'

let venuesInFlight: Promise<VenueResponse[]> | undefined

export function listCategories() {
  return request<ActivityCategoryResponse[]>('/api/categories', { auth: false })
}

export function listVenues() {
  venuesInFlight ??= request<VenueResponse[]>('/api/venues', { auth: false })
    .finally(() => { venuesInFlight = undefined })
  return venuesInFlight
}

export function listActivities(query: ActivityQuery = {}, signal?: AbortSignal) {
  return request<PageResponse<PublicActivityListItemResponse>>(withQuery('/api/activities', query), {
    auth: false, signal,
  })
}

export function getActivity(id: number, signal?: AbortSignal) {
  return request<PublicActivityDetailResponse>(`/api/activities/${id}`, { auth: false, signal })
}
