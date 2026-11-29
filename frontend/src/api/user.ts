import { deleteJson, getJson, postJson, putJson } from './http'

/**
 * 账号与权限（M5-P3）。
 *
 * 只在 {@code multiUser=true} 时可用：桌面版单用户模式调这些接口会得到 409，
 * 前端据 `/auth/me` 的 multiUser 决定要不要显示入口。
 */

export interface UserView {
  id: string
  username: string
  displayName: string
  role: string
  status: string
  lastLoginAt: string | null
  createdAt: string
}

export interface PermissionRow {
  code: string
  name: string
  module: string
}

export interface PermissionMatrix {
  permissions: PermissionRow[]
  roles: Record<string, string[]>
}

export const listUsers = () => getJson<UserView[]>('/users')

export const createUser = (body: { username: string; password: string; displayName?: string; role?: string }) =>
  postJson<UserView>('/users', body)

export const updateUser = (id: string, body: { displayName?: string; role?: string; status?: string }) =>
  putJson<UserView>(`/users/${id}`, body)

export const resetPassword = (id: string, password: string) =>
  putJson<void>(`/users/${id}/password`, { password })

export const removeUser = (id: string) => deleteJson<void>(`/users/${id}`)

export const getPermissionMatrix = () => getJson<PermissionMatrix>('/rbac/matrix')

export interface MeView {
  userId: string
  username: string
  displayName: string
  role: string
  permissions: string[]
  multiUser: boolean
}

export const getMe = () => getJson<MeView>('/auth/me')
