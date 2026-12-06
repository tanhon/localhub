import { describe, expect, it } from 'vitest'
import { datePresetRange, formatDateTime, formatSessionTime, statusLabel, statusTone } from '../utils/format'

describe('display formatting', () => {
  it('calculates browser-local dates and handles a year boundary without mutating its input', () => {
    const now = new Date(2026, 11, 31, 23, 30)
    expect(datePresetRange('today', now)).toEqual({ beginDate: '2026-12-31', endDate: '2026-12-31' })
    expect(datePresetRange('tomorrow', now)).toEqual({ beginDate: '2027-01-01', endDate: '2027-01-01' })
    expect(now.getDate()).toBe(31)
  })

  it('uses Saturday and Sunday for this weekend, including on Sunday', () => {
    const weekend = { beginDate: '2026-12-05', endDate: '2026-12-06' }
    expect(datePresetRange('weekend', new Date(2026, 11, 2))).toEqual(weekend)
    expect(datePresetRange('weekend', new Date(2026, 11, 6))).toEqual(weekend)
  })

  it('formats local Java date times and gracefully handles missing dates', () => {
    expect(formatDateTime('2026-12-06T14:00:00')).toMatch(/12月6日.*周日.*14:00/)
    expect(formatDateTime(null)).toBe('待公布场次')
    expect(formatSessionTime('2026-12-06T14:00:00', '2026-12-06T15:00:00')).toMatch(/14:00 – 15:00$/)
  })

  it.each([
    ['CONFIRMED', '已预约', 'success'],
    ['COMPLETED', '已完成', 'terminal'],
    ['CANCELLED', '已取消', 'terminal'],
    ['WAITING', '候补中', 'neutral'],
    ['SUCCESS', '候补成功', 'success'],
    ['FAILED', '候补失败', 'danger'],
    ['EXPIRED', '已过期', 'terminal'],
  ] as const)('maps %s to a Chinese status and design tone', (status, label, tone) => {
    expect(statusLabel(status)).toBe(label)
    expect(statusTone(status)).toBe(tone)
  })
})
