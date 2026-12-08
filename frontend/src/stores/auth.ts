import { reactive } from 'vue'
import * as authApi from '../api/auth'
import { ApiError, configureAuth, refreshAccessToken, waitForRefresh } from '../api/client'
import { unreadCount } from '../api/member'
import type { CurrentUserResponse, LoginRequest, RegisterRequest } from '../types/api'

const state = reactive({
  accessToken: null as string | null,
  user: null as CurrentUserResponse | null,
  unreadCount: 0,
  initialized: false,
})

let sessionVersion = 0
let sessionUserId: number | null = null
let bootstrapRequest: Promise<void> | undefined
let logoutRequest: Promise<void> | undefined
let endingSession = false

const AGENT_ACTION_REFS_KEY = 'localhub_agent_action_refs_v1'

function clearSession() {
  sessionVersion += 1
  sessionUserId = null
  state.accessToken = null
  state.user = null
  state.unreadCount = 0
  try {
    window.sessionStorage.removeItem(AGENT_ACTION_REFS_KEY)
  } catch {
    // Ignore storage unavailability in non-browser or restricted environments.
  }
}

function isUnauthorized(error: unknown): boolean {
  return error instanceof ApiError && (error.status === 401 || error.code === 401)
}

configureAuth({
  accessToken: () => state.accessToken,
  sessionVersion: () => sessionVersion,
  async refresh() {
    if (endingSession) return false
    try {
      const response = await authApi.refresh()
      if (sessionUserId !== null && sessionUserId !== response.userId) {
        clearSession()
        return false
      }
      sessionUserId = response.userId
      state.accessToken = response.accessToken
      return true
    } catch (error) {
      if (isUnauthorized(error)) {
        clearSession()
        return false
      }
      throw error
    }
  },
})

async function refreshUnreadCount() {
  if (!state.accessToken || endingSession) return
  const version = sessionVersion
  try {
    const count = await unreadCount()
    if (version === sessionVersion && !endingSession) state.unreadCount = count
  } catch {
    // The badge keeps its last known value when the count is temporarily unavailable.
  }
}

async function loadUser() {
  const version = sessionVersion
  const user = await authApi.currentUser()
  if (version === sessionVersion && !endingSession) state.user = user
}

function bootstrap(): Promise<void> {
  if (state.initialized) return Promise.resolve()
  bootstrapRequest ??= (async () => {
    try {
      if (await refreshAccessToken()) await Promise.allSettled([loadUser(), refreshUnreadCount()])
    } catch {
      // Discovery remains available while session restoration is unavailable.
    } finally {
      state.initialized = true
    }
  })()
  return bootstrapRequest
}

async function login(credentials: LoginRequest) {
  await bootstrap()
  await logoutRequest?.catch(() => undefined)
  await waitForRefresh()?.catch(() => undefined)
  const response = await authApi.login(credentials)
  clearSession()
  sessionUserId = response.userId
  state.accessToken = response.accessToken
  try {
    await Promise.all([loadUser(), refreshUnreadCount()])
  } catch (error) {
    clearSession()
    throw error
  }
}

function logout(): Promise<void> {
  if (logoutRequest) return logoutRequest
  endingSession = true
  sessionVersion += 1
  logoutRequest = (async () => {
    try {
      // A rotation already in progress may issue a newer access token and cookie.
      await waitForRefresh()?.catch(() => undefined)
      const [access, refresh] = await Promise.allSettled([
        state.accessToken ? authApi.revokeAccessToken() : Promise.resolve(null),
        authApi.revokeRefreshToken(),
      ])
      const accessRevoked = access.status === 'fulfilled' || isUnauthorized(access.reason)
      if (accessRevoked) state.accessToken = null
      if (refresh.status === 'rejected') throw refresh.reason
      if (!accessRevoked) throw access.reason
      clearSession()
    } finally {
      endingSession = false
      logoutRequest = undefined
    }
  })()
  return logoutRequest
}

const auth = {
  get accessToken() { return state.accessToken },
  get user() { return state.user },
  get unreadCount() { return state.unreadCount },
  get initialized() { return state.initialized },
  bootstrap,
  login,
  register: authApi.register,
  logout,
  refreshUnreadCount,
}

export function useAuth() {
  return auth
}
