import type { ReservationStatus, WaitlistStatus } from '../types/api'

const activityDateTime = new Intl.DateTimeFormat('zh-CN', {
  month: 'long', day: 'numeric', weekday: 'short', hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
})
const time = new Intl.DateTimeFormat('zh-CN', {
  hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
})

export function formatDateTime(value: string | null | undefined): string {
  if (!value) return '待公布场次'
  const date = new Date(value)
  return Number.isFinite(date.getTime()) ? activityDateTime.format(date) : '时间待确认'
}

export function formatSessionTime(start: string, end: string): string {
  const first = new Date(start)
  const last = new Date(end)
  const endLabel = Number.isFinite(last.getTime()) && localDate(first) === localDate(last)
    ? time.format(last)
    : formatDateTime(end)
  return `${formatDateTime(start)} – ${endLabel}`
}

function localDate(date: Date): string {
  const month = String(date.getMonth() + 1).padStart(2, '0')
  const day = String(date.getDate()).padStart(2, '0')
  return `${date.getFullYear()}-${month}-${day}`
}

export function datePresetRange(preset: 'today' | 'tomorrow' | 'weekend', now = new Date()) {
  const start = new Date(now)
  const end = new Date(now)
  if (preset === 'tomorrow') {
    start.setDate(start.getDate() + 1)
    end.setDate(end.getDate() + 1)
  }
  if (preset === 'weekend') {
    const weekday = start.getDay()
    start.setDate(start.getDate() + (weekday === 0 ? -1 : 6 - weekday))
    end.setTime(start.getTime())
    end.setDate(end.getDate() + 1)
  }
  return { beginDate: localDate(start), endDate: localDate(end) }
}

type OrderStatus = ReservationStatus | WaitlistStatus
type Tone = 'success' | 'warning' | 'danger' | 'info' | 'neutral' | 'terminal'

const statuses: Record<OrderStatus, { label: string; tone: Tone }> = {
  CONFIRMED: { label: '已预约', tone: 'success' },
  COMPLETED: { label: '已完成', tone: 'terminal' },
  CANCELLED: { label: '已取消', tone: 'terminal' },
  WAITING: { label: '候补中', tone: 'neutral' },
  SUCCESS: { label: '候补成功', tone: 'success' },
  FAILED: { label: '候补失败', tone: 'danger' },
  EXPIRED: { label: '已过期', tone: 'terminal' },
}

export function statusLabel(status: OrderStatus): string {
  return statuses[status].label
}

export function statusTone(status: OrderStatus): Tone {
  return statuses[status].tone
}
