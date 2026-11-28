import { deleteJson, getJson, postJson, putJson } from '@/api/http'

export interface SessionView {
  id: string
  title: string
  entry: string
  status: string
  lastMessageAt: string | null
  createdAt: string
  /** STRICT / TRUSTED / READONLY（M5-P1）：只影响 CONFIRM 级工具 */
  permissionMode?: string
}

/** 消息上的附件（历史回显用；内容不在这里，只有元数据）。 */
export interface MessageAttachment {
  id: string
  kind: 'image' | 'pdf' | 'docx' | 'xlsx' | string
  name: string
  mime: string | null
  sizeBytes: number
  width: number | null
  height: number | null
  pageCount: number | null
  caption: string | null
  sortNo: number
}

export interface MessageView {
  id: string
  runId: string | null
  seq: number
  role: 'user' | 'assistant' | 'tool' | 'system'
  content: string
  contentType: string
  createdAt: string
  attachments?: MessageAttachment[]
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

/** 会话权限档位：改完下一条消息的第一次工具判定就生效（后端不回缓存）。 */
export function setSessionPermission(sessionId: string, mode: string): Promise<SessionView> {
  return putJson<SessionView>(`/sessions/${encodeURIComponent(sessionId)}/permission`, { mode })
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

/** 发送时随消息带上的附件引用（字节已经传完，这里只报 fileId）。 */
export interface SendAttachmentRef {
  fileId: string
  kind: string
  caption?: string
}

export function sendMessage(
  sessionId: string,
  text: string,
  attachments: SendAttachmentRef[] = [],
  /** 本轮要预加载的技能 id（聊天栏里选中的） */
  skills: string[] = [],
): Promise<SendResult> {
  return postJson<SendResult>(`/sessions/${encodeURIComponent(sessionId)}/messages`, {
    text,
    attachments,
    skills,
  })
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
  /** P-1 探测结论：SUPPORTED / VISION_ONLY / UNSUPPORTED；null = 没探测过 */
  visionState: string | null
  createdAt: string
  updatedAt: string
}

/** 当前生效模型的能力（M3.5 P3）：前端据此决定图片入口是否可用。 */
export interface ActiveModelView {
  id: string
  model: string
  vision: boolean
  visionState: string | null
}

export function getActiveModel(): Promise<ActiveModelView | null> {
  return getJson<ActiveModelView | null>('/models/active')
}

/** 探测某模型的图片能力；state=UNKNOWN 表示"没测出来"（端点/凭证问题），不写库。 */
export interface VisionProbeResult {
  state: 'SUPPORTED' | 'UNSUPPORTED' | 'UNKNOWN' | string
  detail: string
}

export function probeModel(id: string): Promise<VisionProbeResult> {
  return postJson<VisionProbeResult>(`/models/${encodeURIComponent(id)}/probe`)
}

/** 切换"当前对话使用"的模型（会同时设为默认 + 启用）。 */
export function activateModel(id: string): Promise<ActiveModelView | null> {
  return postJson<ActiveModelView | null>(`/models/${encodeURIComponent(id)}/activate`)
}

/** 删除模型配置（软删，列表自动过滤，数据可恢复）。 */
export function deleteModel(id: string): Promise<void> {
  return deleteJson(`/models/${encodeURIComponent(id)}`)
}

/** 手工标记能力；传空串 = 清除标记（回到"未探测"，下次自动重测）。 */
export function markModelVision(id: string, visionState: string): Promise<ModelView> {
  return postJson<ModelView>(`/models/${encodeURIComponent(id)}/capability`, { vision: visionState })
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
