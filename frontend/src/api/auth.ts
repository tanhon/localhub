import type { CurrentUserResponse, LoginRequest, LoginResponse, RegisterRequest } from '../types/api'
import { request } from './client'

export function login(body: LoginRequest) {
  return request<LoginResponse>('/api/auth/login', { method: 'POST', body, auth: false })
}

export function register(body: RegisterRequest) {
  return request<CurrentUserResponse>('/api/auth/register', { method: 'POST', body, auth: false })
}

export function refresh() {
  return request<LoginResponse>('/api/auth/refresh', { method: 'POST', auth: false })
}

export function currentUser() {
  return request<CurrentUserResponse>('/api/auth/me')
}

export function revokeAccessToken() {
  return request<null>('/api/auth/logout', { method: 'POST', retryAuth: false })
}

export function revokeRefreshToken() {
  return request<null>('/api/auth/refresh/logout', { method: 'POST', auth: false })
}
