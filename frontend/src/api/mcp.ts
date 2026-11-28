import { deleteJson, getJson, postJson, putJson } from './http'

/**
 * MCP 服务（M5-P2 续）。
 *
 * 密钥只在新增/修改时提交一次，之后任何接口都只回 `hasSecret` 布尔值——
 * 与模型设置里的 apiKey 同一口径，前端不持有明文。
 */
export interface McpTemplate {
  key: string
  displayName: string
  transport: string
  command: string
  args: string[]
  url: string
  authMode: string
  secretName: string
  description: string
}

export interface McpTool {
  name: string
  description: string
}

export interface McpServer {
  id: string
  serverKey: string
  displayName: string
  templateKey: string
  transport: string
  command: string
  args: string[]
  url: string
  hasSecret: boolean
  allowTools: string[]
  tools: McpTool[]
  enabled: boolean
  lastStatus: string
  lastError: string
  lastProbeAt: string | null
  createdAt: string
  /** 以下来自 agent 的实时状态 */
  running?: boolean
  liveTools?: number
  pid?: number | null
  restarts?: number
}

export interface McpDraft {
  displayName?: string
  templateKey?: string
  transport?: string
  command?: string
  args?: string[]
  url?: string
  apiKey?: string
  env?: Record<string, string>
  headers?: Record<string, string>
  allowTools?: string
  enabled?: boolean
}

export const listTemplates = () => getJson<McpTemplate[]>('/mcp/templates')
export const listServers = () => getJson<McpServer[]>('/mcp/servers')
export const createServer = (body: McpDraft) => postJson<McpServer>('/mcp/servers', body)
export const updateServer = (id: string, body: McpDraft) =>
  putJson<McpServer>(`/mcp/servers/${id}`, body)
export const setServerEnabled = (id: string, enabled: boolean) =>
  putJson<McpServer>(`/mcp/servers/${id}/enabled`, { enabled })
export const setServerAllowTools = (id: string, allowTools: string) =>
  putJson<McpServer>(`/mcp/servers/${id}/allow-tools`, { allowTools })
export const probeServer = (id: string) =>
  postJson<{ ok: boolean; tools: McpTool[]; error: string; status: string }>(
    `/mcp/servers/${id}/probe`,
    {},
  )
export const removeServer = (id: string) => deleteJson<void>(`/mcp/servers/${id}`)
