import { postJson } from '@/api/http'

export interface LoginResponse {
  accessToken: string
  tokenType: string
  expiresIn: number
  user: { username: string; displayName: string; role: string }
}

export function login(username: string, password: string): Promise<LoginResponse> {
  return postJson<LoginResponse>('/auth/login', { username, password })
}
