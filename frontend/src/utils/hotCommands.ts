import { ApiError } from '../api/client'
import { isHotEntryUnavailable, queryHotCommand, submitHotCommand } from '../api/hotReservation'
import type { HotCommandKind, HotCommandResponse } from '../types/api'

const STORAGE_KEY = 'localhub.hot-commands.v1'
const RECORD_TTL_MS = 24 * 60 * 60 * 1000
const DEFAULT_POLL_DELAYS_MS = [220, 320, 450, 650, 850, 1000, 1000, 1000, 1200, 1200, 1500, 1500]

export interface PendingHotCommand {
  key: string
  userId: number
  sessionId: number
  type: HotCommandKind
  targetId: number | null
  requestId: string
  status: 'ACCEPTED' | 'UNKNOWN'
  updatedAt: number
}

export interface HotCommandOutcome {
  outcome: 'SUCCEEDED' | 'FAILED' | 'PENDING_CONFIRM'
  requestId: string
  response: HotCommandResponse
}

export interface HotCommandRunOptions {
  signal?: AbortSignal
  pollDelaysMs?: number[]
  onProgress?: (status: 'ACCEPTED' | 'UNKNOWN') => void
}

export function hotCommandKey(
  userId: number,
  sessionId: number,
  type: HotCommandKind,
  targetId: number | null = null,
): string {
  return `${userId}:${sessionId}:${type}:${targetId ?? 0}`
}

export function generateHotRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID().toLowerCase()
  }
  const hex = '0123456789abcdef'
  const bytes = new Uint8Array(16)
  if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
    crypto.getRandomValues(bytes)
  } else {
    for (let i = 0; i < 16; i += 1) bytes[i] = Math.floor(Math.random() * 256)
  }
  bytes[6] = ((bytes[6] ?? 0) & 0x0f) | 0x40
  bytes[8] = ((bytes[8] ?? 0) & 0x3f) | 0x80
  let out = ''
  for (let i = 0; i < 16; i += 1) {
    const b = bytes[i] ?? 0
    out += hex[b >> 4]! + hex[b & 0x0f]!
    if (i === 3 || i === 5 || i === 7 || i === 9) out += '-'
  }
  return out
}

function readStore(): Record<string, PendingHotCommand> {
  if (typeof window === 'undefined' || !window.localStorage) return {}
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY)
    if (!raw) return {}
    const parsed = JSON.parse(raw) as Record<string, PendingHotCommand>
    const now = Date.now()
    const clean: Record<string, PendingHotCommand> = {}
    for (const [key, item] of Object.entries(parsed)) {
      if (item && typeof item.requestId === 'string' && now - item.updatedAt < RECORD_TTL_MS) {
        clean[key] = item
      }
    }
    return clean
  } catch {
    return {}
  }
}

function writeStore(store: Record<string, PendingHotCommand>) {
  if (typeof window === 'undefined' || !window.localStorage) return
  try {
    const keys = Object.keys(store)
    if (!keys.length) window.localStorage.removeItem(STORAGE_KEY)
    else window.localStorage.setItem(STORAGE_KEY, JSON.stringify(store))
  } catch {
    /* ignore storage quota / privacy mode failures */
  }
}

export function getPendingHotCommand(
  userId: number,
  sessionId: number,
  type: HotCommandKind,
  targetId: number | null = null,
): PendingHotCommand | null {
  const key = hotCommandKey(userId, sessionId, type, targetId)
  return readStore()[key] ?? null
}

export function listPendingHotCommands(userId: number): PendingHotCommand[] {
  return Object.values(readStore()).filter((item) => item.userId === userId)
}

export function savePendingHotCommand(record: PendingHotCommand) {
  const store = readStore()
  store[record.key] = { ...record, updatedAt: Date.now() }
  writeStore(store)
}

export function clearPendingHotCommand(key: string) {
  const store = readStore()
  if (key in store) {
    delete store[key]
    writeStore(store)
  }
}

function sleep(ms: number, signal?: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    if (signal?.aborted) {
      reject(signal.reason ?? new DOMException('Aborted', 'AbortError'))
      return
    }
    const timer = setTimeout(() => {
      signal?.removeEventListener('abort', onAbort)
      resolve()
    }, ms)
    function onAbort() {
      clearTimeout(timer)
      reject(signal?.reason ?? new DOMException('Aborted', 'AbortError'))
    }
    signal?.addEventListener('abort', onAbort, { once: true })
  })
}

async function pollUntilSettled(
  record: PendingHotCommand,
  initial: HotCommandResponse,
  options: HotCommandRunOptions,
): Promise<HotCommandOutcome> {
  let latest = initial
  if (latest.status === 'SUCCEEDED' || latest.status === 'FAILED') {
    clearPendingHotCommand(record.key)
    return { outcome: latest.status, requestId: record.requestId, response: latest }
  }

  savePendingHotCommand({ ...record, status: latest.status })
  options.onProgress?.(latest.status)

  if (latest.status === 'UNKNOWN') {
    return { outcome: 'PENDING_CONFIRM', requestId: record.requestId, response: latest }
  }

  const delays = options.pollDelaysMs ?? DEFAULT_POLL_DELAYS_MS
  for (const delay of delays) {
    await sleep(delay, options.signal)
    latest = await queryHotCommand(record.sessionId, record.requestId, options.signal)
    if (latest.status === 'SUCCEEDED' || latest.status === 'FAILED') {
      clearPendingHotCommand(record.key)
      return { outcome: latest.status, requestId: record.requestId, response: latest }
    }
    savePendingHotCommand({ ...record, status: latest.status })
    options.onProgress?.(latest.status)
    if (latest.status === 'UNKNOWN') {
      return { outcome: 'PENDING_CONFIRM', requestId: record.requestId, response: latest }
    }
  }

  savePendingHotCommand({ ...record, status: 'UNKNOWN' })
  return { outcome: 'PENDING_CONFIRM', requestId: record.requestId, response: latest }
}

export async function executeHotCommand(
  params: {
    userId: number
    sessionId: number
    type: HotCommandKind
    targetId?: number | null
  },
  options: HotCommandRunOptions = {},
): Promise<HotCommandOutcome> {
  const targetId = params.targetId ?? null
  const key = hotCommandKey(params.userId, params.sessionId, params.type, targetId)
  const existing = readStore()[key]
  const requestId = existing?.requestId ?? generateHotRequestId()
  const record: PendingHotCommand = {
    key,
    userId: params.userId,
    sessionId: params.sessionId,
    type: params.type,
    targetId,
    requestId,
    status: 'ACCEPTED',
    updatedAt: Date.now(),
  }

  savePendingHotCommand(record)
  try {
    const response = await submitHotCommand(
      params.sessionId,
      { requestId, type: params.type, targetId },
      options.signal,
    )
    return await pollUntilSettled(record, response, options)
  } catch (error) {
    if (error instanceof ApiError && (
      (error.status >= 400 && error.status < 500) || (!existing && isHotEntryUnavailable(error))
    )) {
      clearPendingHotCommand(key)
    }
    throw error
  }
}

export async function recheckHotCommand(
  record: PendingHotCommand,
  options: HotCommandRunOptions = {},
): Promise<HotCommandOutcome> {
  const queried = await queryHotCommand(record.sessionId, record.requestId, options.signal)
  if (queried.status !== 'UNKNOWN') {
    return pollUntilSettled(record, queried, options)
  }
  const retried = await submitHotCommand(
    record.sessionId,
    { requestId: record.requestId, type: record.type, targetId: record.targetId },
    options.signal,
  )
  return pollUntilSettled(record, retried, options)
}

export function isHotSessionConflictError(error: unknown): boolean {
  return error instanceof ApiError && error.status === 409 && error.message.includes('热点')
}

export function isSoldOutFailureReason(reason: string | null | undefined): boolean {
  if (!reason) return false
  return /名额.*满|余量不足|无剩余|候补|已满|已约满/.test(reason)
}
