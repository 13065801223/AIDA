import { deleteJson, getJson, postJson } from '@/api/http'

/**
 * 知识库 API（M3）。
 *
 * 上传已抽到 `@/files/upload`（聊天附件共用同一套分片直传）；
 * 这里保留 re-export，避免调用方（知识库页）跟着改 import。
 */
export { uploadFile } from '@/files/upload'
export type { PresignPart, PresignResponse, UploadProgress, UploadStateView } from '@/files/upload'

export interface DocumentView {
  id: string
  name: string
  mime: string | null
  sizeBytes: number
  /** PENDING / PARSING / EMBEDDING / READY / FAILED */
  status: string
  error: string | null
  chunkCount: number
  tokenCount: number
  collection: string | null
  vectorModel: string | null
  dim: number
  source: string
  fileId: string | null
  createdAt: string
  finishedAt: string | null
}

export interface ChunkView {
  id: string
  docId: string
  docName: string
  seq: number
  content: string
  tokens: number
  heading: string | null
}

export interface Citation {
  runId: string
  docId: string
  docName: string
  chunkId: string
  seq: number
  score: number
  quote: string
}

export interface SearchHit {
  docId: string
  docName: string
  chunkId: string
  seq: number
  score: number
  quote: string
}

// ---------------------------------------------------------------- 文档

export function listDocuments(limit = 100): Promise<DocumentView[]> {
  return getJson<DocumentView[]>(`/knowledge/documents?limit=${limit}`)
}

export function deleteDocument(docId: string): Promise<{ id: string; deleted: boolean }> {
  return deleteJson(`/knowledge/documents/${encodeURIComponent(docId)}`)
}

export function getChunk(chunkId: string): Promise<ChunkView> {
  return getJson<ChunkView>(`/knowledge/chunks/${encodeURIComponent(chunkId)}`)
}

export function listDocumentChunks(docId: string, offset = 0, limit = 20): Promise<{ items: ChunkView[]; total: number }> {
  return getJson(`/knowledge/documents/${encodeURIComponent(docId)}/chunks?offset=${offset}&limit=${limit}`)
}

export function searchKnowledge(query: string, topN = 5): Promise<{ query: string; hits: SearchHit[]; topK: number }> {
  return postJson('/knowledge/search', { query, topN })
}

export function listCitations(sessionId: string): Promise<Citation[]> {
  return getJson<Citation[]>(`/knowledge/sessions/${encodeURIComponent(sessionId)}/citations`)
}

export function listMemories(limit = 50): Promise<Array<Record<string, unknown>>> {
  return getJson(`/knowledge/memories?limit=${limit}`)
}
