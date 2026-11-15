import { deleteJson, getJson, postJson, putJson } from '@/api/http'

export interface SessionView {
  id: string
  title: string
  entry: string
  status: string
  lastMessageAt: string | null
  createdAt: string
}

export interface MessageView {
  id: string
  runId: string | null
  seq: number
  role: 'user' | 'assistant' | 'tool' | 'system'
  content: string
  contentType: string
  createdAt: string
}

export interface RunSnapshot {
  runId: string
  status: string
  lastSeq: number
}

export interface SendResult {
  runId: string
  userMessageId: string
  userMessageSeq: number
}

export interface ApprovalView {
  approvalId: string
  runId: string
  toolCallId: string
  toolName: string
  level: string
  reason: string
  input: Record<string, unknown>
  inputDigest: string
  status: string
  entry: string
  /** epoch millis */
  expiresAt: number
}

export function listSessions(limit = 50): Promise<SessionView[]> {
  return getJson<SessionView[]>(`/sessions?limit=${limit}`)
}

export function createSession(title?: string): Promise<SessionView> {
  return postJson<SessionView>('/sessions', title ? { title } : {})
}

export function deleteSession(id: string): Promise<{ id: string; softDeleted: boolean }> {
  return deleteJson(`/sessions/${encodeURIComponent(id)}`)
}

export function listMessages(sessionId: string, afterSeq = 0, limit = 200): Promise<{
  items: MessageView[]
  lastSeq: number
  hasMore: boolean
}> {
  return getJson(
    `/sessions/${encodeURIComponent(sessionId)}/messages?afterSeq=${afterSeq}&limit=${limit}`,
  )
}

export function sendMessage(sessionId: string, text: string): Promise<SendResult> {
  return postJson<SendResult>(`/sessions/${encodeURIComponent(sessionId)}/messages`, { text })
}

export function getRun(runId: string): Promise<RunSnapshot> {
  return getJson<RunSnapshot>(`/runs/${encodeURIComponent(runId)}`)
}

export function cancelRun(runId: string): Promise<{ runId: string; cancelled: boolean }> {
  return postJson(`/runs/${encodeURIComponent(runId)}/cancel`)
}

export function listPendingApprovals(): Promise<ApprovalView[]> {
  return getJson<ApprovalView[]>('/approvals?status=PENDING')
}

export function decideApproval(
  approvalId: string,
  decision: 'APPROVE' | 'DENY',
  comment?: string,
): Promise<{ approvalId: string; status: string; decidedAt: number }> {
  return postJson(`/approvals/${encodeURIComponent(approvalId)}/decision`, { decision, comment })
}

// ---------------------------------------------------------------- 模型配置

export interface ModelView {
  id: string
  name: string
  purpose: string
  baseUrl: string
  model: string
  temperature: number | null
  maxTokens: number | null
  isDefault: boolean
  isFallback: boolean
  enabled: boolean
  apiKeyMasked: string
  createdAt: string
  updatedAt: string
}

export interface ModelRequest {
  name: string
  purpose?: string
  baseUrl: string
  model: string
  apiKey?: string
  temperature?: number
  maxTokens?: number
  isDefault?: boolean
  isFallback?: boolean
  enabled?: boolean
}

export function listModels(): Promise<ModelView[]> {
  return getJson<ModelView[]>('/models')
}

export function createModel(body: ModelRequest): Promise<ModelView> {
  return postJson<ModelView>('/models', body)
}

export function updateModel(id: string, body: ModelRequest): Promise<ModelView> {
  return putJson<ModelView>(`/models/${encodeURIComponent(id)}`, body)
}
