import { getJson, postJson } from '@/api/http'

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
    /** 是否多用户模式（server / 桌面本地多账号）；决定是否显示"账号"入口 */
    multiUser?: boolean
  }
}

export interface SetupStatus {
  /** 库里一个账号都没有：显示"创建管理员"而不是登录框 */
  required: boolean
}

export function login(username: string, password: string, remember = true): Promise<LoginResponse> {
  return postJson<LoginResponse>('/auth/login', { username, password, remember })
}

/** 首次初始化：创建管理员并直接拿到 token（同时记住本设备） */
export function setupAdmin(
  username: string,
  password: string,
  displayName: string,
): Promise<LoginResponse> {
  return postJson<LoginResponse>('/auth/setup', { username, password, displayName })
}

export function setupStatus(): Promise<SetupStatus> {
  return getJson<SetupStatus>('/auth/setup')
}

/** 本机凭据免密登录：没有凭据会 401，属于正常状态 */
export function deviceLogin(): Promise<LoginResponse> {
  return postJson<LoginResponse>('/auth/device')
}

/** 退出登录：服务端吊销本机凭据并删除 device.token */
export function logout(): Promise<void> {
  return postJson<void>('/auth/logout')
}
