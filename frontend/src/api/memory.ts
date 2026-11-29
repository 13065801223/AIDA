import { deleteJson, getJson, putJson } from './http'

/**
 * 记忆与上下文（M5-P3）。
 *
 * 三块数据一个页面：长期记忆（记得什么）、压缩记录（还看得见什么）、
 * 任务卡（不能忘什么）。它们是同一个问题的三个面，拆成三个页面反而难对照。
 */

export type MemoryKind = 'FACT' | 'PREFERENCE' | 'EVENT'

export interface MemoryItem {
  id: string
  kind: MemoryKind
  content: string
  hits: number
  lastHitAt: string | null
  createdAt: string
  pinned: boolean
  pinnedAt: string | null
  sourceSessionId: string | null
}

export interface MemoryStats {
  total: number
  byKind: Record<string, number>
  pinned: number
}

export interface MemoryPage {
  items: MemoryItem[]
  stats: MemoryStats
}

export interface CompactionEvent {
  id: string
  sessionId: string | null
  runId: string
  layer: number
  layerName: string
  trigger: string
  beforeMessages: number
  afterMessages: number
  droppedMessages: number
  tokensBefore: number
  tokensAfter: number
  windowTokens: number
  createdAt: string
  transcriptPath?: string
  dropped?: { role: string; preview: string }[]
  taskCard?: { goal?: string; constraints?: string[] } | null
}

export interface TaskCardView {
  sessionId: string
  title: string | null
  updatedAt: string | null
  taskCard: { goal?: string; constraints?: string[] } | null
}

export const listMemories = (params: { kind?: string; q?: string; limit?: number; offset?: number }) => {
  const search = new URLSearchParams()
  if (params.kind && params.kind !== 'ALL') search.set('kind', params.kind)
  if (params.q) search.set('q', params.q)
  search.set('limit', String(params.limit ?? 100))
  search.set('offset', String(params.offset ?? 0))
  return getJson<MemoryPage>(`/memory/items?${search.toString()}`)
}

export const pinMemory = (id: string, pinned: boolean) =>
  putJson<MemoryItem>(`/memory/items/${id}/pin`, { pinned })

export const removeMemory = (id: string) => deleteJson<{ id: string; deleted: boolean }>(`/memory/items/${id}`)

export const listCompactions = (params: { sessionId?: string; limit?: number }) => {
  const search = new URLSearchParams()
  if (params.sessionId) search.set('sessionId', params.sessionId)
  search.set('limit', String(params.limit ?? 50))
  return getJson<CompactionEvent[]>(`/memory/compactions?${search.toString()}`)
}

export const getCompaction = (id: string) => getJson<CompactionEvent>(`/memory/compactions/${id}`)

export const getTaskCard = (sessionId: string) =>
  getJson<TaskCardView>(`/memory/task-card?sessionId=${encodeURIComponent(sessionId)}`)
