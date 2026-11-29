import { postJson } from '@/api/http'

export interface LoginResponse {
  accessToken: string
  tokenType: string
  expiresIn: number
  user: {
    username: string
    displayName: string
    role: string
    /** M5-P3：sys_user.id（业务表的 user_id 就是它） */
    userId?: string
    /** 是否多用户模式（server）；桌面版为 false，不显示账号管理入口 */
    multiUser?: boolean
  }
}

export function login(username: string, password: string): Promise<LoginResponse> {
  return postJson<LoginResponse>('/auth/login', { username, password })
}
