export interface ApiResponse<T> {
  code: number
  message: string
  data: T
}

export interface PageResponse<T> {
  total: number
  totalPages: number
  pageNum: number
  pageSize: number
  records: T[]
}

export interface LoginRequest {
  email: string
  password: string
}

export interface RegisterRequest extends LoginRequest {
  confirmPassword: string
}

export interface LoginResponse {
  accessToken: string
  tokenType: string
  expiresAt: string
  userId: number
  displayName: string
}

export type SystemRole = 'USER' | 'ORGANIZER' | 'ADMIN'
export type AppUserStatus = 'ENABLED' | 'DISABLED'

export interface CurrentUserResponse {
  id: number
  email: string
  displayName: string
  avatarUrl: string | null
  systemRole: SystemRole
}

export interface ActivityCategoryResponse {
  id: number
  name: string
  iconUrl: string | null
  sortOrder: number
}

export interface VenueResponse {
  id: number
  name: string
  city: string
  district: string
  address: string
  description: string | null
  contactPhone: string | null
}

export type ActivitySort = 'HOT_FIRST' | 'TIME'

export interface ActivityQuery {
  keyword?: string
  categoryId?: number
  city?: string
  district?: string
  beginDate?: string
  endDate?: string
  pageNum?: number
  pageSize?: number
  hotOnly?: boolean
  sort?: ActivitySort
}

export interface PublicActivityListItemResponse {
  id: number
  title: string
  summary: string | null
  coverUrl: string | null
  categoryId: number
  categoryName: string
  venueId: number
  venueName: string
  city: string
  district: string
  address: string
  nextSessionStartTime: string | null
  hasHotSession?: boolean
}

export interface PublicActivitySessionResponse {
  id: number
  startTime: string
  endTime: string
  bookingStartTime: string
  bookingEndTime: string
  locationDetail: string | null
  capacity: number
  remainingCapacity: number
  hotMode?: boolean
  hotPaused?: boolean
}

export interface PublicActivityDetailResponse {
  id: number
  title: string
  summary: string | null
  description: string | null
  coverUrl: string | null
  categoryId: number
  categoryName: string
  categoryIconUrl: string | null
  venueId: number
  venueName: string
  city: string
  district: string
  address: string
  venueDescription: string | null
  contactPhone: string | null
  publishedAt: string
  sessions: PublicActivitySessionResponse[]
}

export type ReservationStatus = 'CONFIRMED' | 'COMPLETED' | 'CANCELLED'
export type WaitlistStatus = 'WAITING' | 'SUCCESS' | 'FAILED' | 'CANCELLED' | 'EXPIRED'

export interface ReservationResponse {
  id: number
  sessionId: number
  status: ReservationStatus
  reservedAt: string
  cancelledAt: string | null
}

export interface ReservationListItemResponse extends ReservationResponse {
  activityId: number
  activityTitle: string
  venueName: string
  startTime: string
  endTime: string
  hotMode?: boolean
}

export interface WaitlistResponse {
  id: number
  sessionId: number
  status: WaitlistStatus
  joinedAt: string
  reservationOrderId: number | null
  processedAt: string | null
}

export interface WaitlistListItemResponse extends WaitlistResponse {
  activityId: number
  activityTitle: string
  venueName: string
  startTime: string
  endTime: string
  failureReason: string | null
  statusHint: string | null
  hotMode?: boolean
}

export type HotCommandKind =
  | 'RESERVE'
  | 'JOIN_WAITLIST'
  | 'LEAVE_WAITLIST'
  | 'CANCEL_RESERVATION'

export type HotCommandStatus = 'ACCEPTED' | 'UNKNOWN' | 'SUCCEEDED' | 'FAILED'

export interface HotCommandRequest {
  requestId: string
  type: HotCommandKind
  targetId?: number | null
}

export interface HotCommandResponse {
  requestId: string
  status: HotCommandStatus
  businessId: number | null
  reason: string | null
}

export interface NotificationListItemResponse {
  id: number
  type: string
  title: string
  content: string
  bizType: string | null
  bizId: number | null
  isRead: 0 | 1
  readAt: string | null
  createdAt: string
  occurredAt: string
}

export type ActivityStatus = 'DRAFT' | 'PUBLISHED' | 'CANCELLED'
export type ActivitySessionStatus = 'SCHEDULED' | 'CANCELLING' | 'CANCELLED'

export interface AdminActivityQuery {
  keyword?: string
  status?: ActivityStatus
  categoryId?: number
  venueId?: number
  creatorId?: number
  pageNum?: number
  pageSize?: number
}

export interface AdminActivityListItemResponse {
  id: number
  categoryId: number
  categoryName: string
  venueId: number
  venueName: string
  creatorId: number
  title: string
  summary: string | null
  coverUrl: string | null
  status: ActivityStatus
  publishedAt: string | null
  createdAt: string
  updatedAt: string
}

export interface AdminActivityResponse {
  id: number
  categoryId: number
  venueId: number
  creatorId: number
  title: string
  summary: string | null
  description: string | null
  coverUrl: string | null
  status: ActivityStatus
  publishedAt: string | null
  createdAt: string
  updatedAt: string
}

export interface CreateActivityRequest {
  categoryId: number
  venueId: number
  title: string
  summary: string
  description: string
  coverUrl: string | null
}

export interface UpdateActivityRequest {
  categoryId?: number
  venueId?: number
  title?: string
  summary?: string
  description?: string
  coverUrl?: string | null
  reason?: string | null
}

export interface AdminActivitySessionResponse {
  id: number
  activityId: number
  startTime: string
  endTime: string
  bookingStartTime: string
  bookingEndTime: string
  locationDetail: string | null
  capacity: number
  remainingCapacity: number
  status: ActivitySessionStatus
  createdAt: string
  updatedAt: string
}

export interface CreateActivitySessionRequest {
  startTime: string
  endTime: string
  bookingStartTime: string
  bookingEndTime: string
  locationDetail: string | null
  capacity: number
}

export interface UpdateActivitySessionRequest extends CreateActivitySessionRequest {
  reason?: string | null
}
