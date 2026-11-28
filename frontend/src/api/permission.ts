import { deleteJson, getJson, postJson, putJson } from './http'

/**
 * 权限策略（M5-P1）。
 *
 * 三档语义在后端 PermissionMode 里定义，前端只负责展示与改值：
 * STRICT 每次确认 / TRUSTED 自动批准并审计 / READONLY 拒绝改动类操作。
 */
export interface PermRule {
  id: string
  subject: string
  toolName: string
  pattern: string
  /** ALLOW / CONFIRM / DENY */
  level: string
  /** ALL / WEB / SCHEDULE / WECHAT / QQ */
  entryScope: string
  /** 越小越优先 */
  priority: number
  enabled: boolean
  /** BUILTIN / USER */
  source: string
}

export interface ToolDefault {
  name: string
  level: string
  reason: string
}

export interface McpPolicy {
  prefix: string
  allowTools: string[]
  denyPatterns: string[]
}

export const listPermRules = () => getJson<PermRule[]>('/permissions/rules')

export const createPermRule = (body: {
  toolName: string
  level: string
  pattern?: string
  subject?: string
  entryScope?: string
  priority?: number
  enabled?: boolean
}) => postJson<PermRule>('/permissions/rules', body)

export const updatePermRule = (id: string, body: {
  pattern?: string
  level?: string
  priority?: number
  enabled?: boolean
}) => putJson<PermRule>(`/permissions/rules/${id}`, body)

export const removePermRule = (id: string) => deleteJson<void>(`/permissions/rules/${id}`)

/** 拖拽排序：ids 顺序即最终优先级（后端按 10 递增重排）。 */
export const reorderPermRules = (ids: string[]) =>
  putJson<PermRule[]>('/permissions/rules/order', { ids })

export const listToolDefaults = () => getJson<ToolDefault[]>('/tools')

export const getMcpPolicy = () => getJson<McpPolicy>('/permissions/mcp')
