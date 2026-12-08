import type { ActivitySessionStatus, ActivityStatus } from '../types/api'

export function activityStatusLabel(status: ActivityStatus): string {
  switch (status) {
    case 'DRAFT': return '草稿'
    case 'PUBLISHED': return '已发布'
    case 'CANCELLED': return '已取消'
  }
}

export function activityStatusTone(status: ActivityStatus): 'warning' | 'success' | 'terminal' {
  switch (status) {
    case 'DRAFT': return 'warning'
    case 'PUBLISHED': return 'success'
    case 'CANCELLED': return 'terminal'
  }
}

export function sessionStatusLabel(status: ActivitySessionStatus): string {
  switch (status) {
    case 'SCHEDULED': return '正常开放'
    case 'CANCELLING': return '取消处理中'
    case 'CANCELLED': return '已取消'
  }
}

export function sessionStatusTone(status: ActivitySessionStatus): 'success' | 'warning' | 'terminal' {
  switch (status) {
    case 'SCHEDULED': return 'success'
    case 'CANCELLING': return 'warning'
    case 'CANCELLED': return 'terminal'
  }
}

/** Converts backend ISO LocalDateTime ('2030-05-01T14:00:00') to HTML datetime-local value ('2030-05-01T14:00'). */
export function toDateTimeInput(value: string | null | undefined): string {
  if (!value) return ''
  const match = value.match(/^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2})/)
  return match ? match[1] : ''
}

/** Converts HTML datetime-local value ('2030-05-01T14:00') to backend LocalDateTime ('2030-05-01T14:00:00'). */
export function toLocalDateTimePayload(value: string): string {
  const trimmed = value.trim()
  if (!trimmed) return ''
  return /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(trimmed) ? `${trimmed}:00` : trimmed
}

function pad2(n: number) {
  return String(n).padStart(2, '0')
}

function formatInputDate(date: Date): string {
  return `${date.getFullYear()}-${pad2(date.getMonth() + 1)}-${pad2(date.getDate())}T${pad2(date.getHours())}:${pad2(date.getMinutes())}`
}

/** Provides sensible default future times for a new session form. */
export function defaultSessionFormTimes() {
  const now = new Date()
  const start = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 3, 14, 0)
  const end = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 3, 16, 0)
  const bookingStart = new Date(now.getFullYear(), now.getMonth(), now.getDate(), now.getHours(), 0)
  const bookingEnd = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 3, 12, 0)
  return {
    startTime: formatInputDate(start),
    endTime: formatInputDate(end),
    bookingStartTime: formatInputDate(bookingStart),
    bookingEndTime: formatInputDate(bookingEnd),
  }
}
