import { deleteJson, getJson, postJson, authHeaders } from '@/api/http'
import { apiUrl } from '@/api/runtime'

/**
 * 知识库 API（M3）。
 *
 * 上传是"预签名分片直传"：后端只签 URL，字节从浏览器直接进对象存储，
 * 不经过 Java 进程——500MB 走一遍后端内存既慢又容易把堆打满。
 */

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

export interface PresignPart {
  partNumber: number
  url: string
}

export interface PresignResponse {
  fileId: string
  objectKey: string
  mode: 'MINIO' | 'LOCAL'
  partSize: number
  totalParts: number
  parts: PresignPart[]
}

export interface UploadStateView {
  fileId: string
  status: string
  partSize: number
  totalParts: number
  received: number[]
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

export interface UploadProgress {
  fileId: string
  name: string
  /** 0~100 */
  percent: number
  phase: 'presign' | 'upload' | 'complete' | 'done' | 'error'
  uploadedParts: number
  totalParts: number
  message?: string
}

/** 同时上传几片：3 路是"跑满带宽"与"不把浏览器连接池占死"的折中。 */
const PART_CONCURRENCY = 3
const PART_RETRY = 2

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

// ---------------------------------------------------------------- 上传

/** 超过这个大小就不算摘要：整文件读进内存会给 500MB 的文件分配 500MB ArrayBuffer。 */
const HASH_LIMIT_BYTES = 32 * 1024 * 1024

async function sha256Of(file: File): Promise<string> {
  // 摘要只用于"这份文件是不是同一份"的辅助记录；为了它把大文件读进内存，
  // 正好会毁掉"上传大文件不卡浏览器"这条验收，所以大文件直接跳过。
  if (file.size > HASH_LIMIT_BYTES || !crypto?.subtle) {
    return ''
  }
  try {
    const buffer = await file.arrayBuffer()
    const digest = await crypto.subtle.digest('SHA-256', buffer)
    return Array.from(new Uint8Array(digest))
      .map((byte) => byte.toString(16).padStart(2, '0'))
      .join('')
  } catch {
    return ''
  }
}

async function putPart(part: PresignPart, blob: Blob, local: boolean): Promise<void> {
  const url = part.url.startsWith('http') ? part.url : apiUrl(part.url.replace(/^\/api\/v1/, ''))
  const headers: Record<string, string> = local
    ? authHeaders({ 'Content-Type': 'application/octet-stream' })
    : {}
  let lastError: unknown = null
  for (let attempt = 0; attempt <= PART_RETRY; attempt += 1) {
    try {
      const response = await fetch(url, { method: 'PUT', body: blob, headers })
      if (!response.ok) {
        throw new Error(`分片 ${part.partNumber} 上传失败：HTTP ${response.status}`)
      }
      return
    } catch (error) {
      lastError = error
      // 单片重试：大文件里偶发的网络抖动不该让整个上传从头再来
      await new Promise((resolve) => setTimeout(resolve, 300 * (attempt + 1)))
    }
  }
  throw lastError instanceof Error ? lastError : new Error(`分片 ${part.partNumber} 上传失败`)
}

/**
 * 上传一个文件：presign → 断点续传检查 → 3 路并行分片 → complete。
 *
 * 返回 documentId，后续状态由文档列表轮询（PARSING/EMBEDDING/READY）。
 */
export async function uploadFile(
  file: File,
  onProgress?: (progress: UploadProgress) => void,
): Promise<{ fileId: string; documentId: string }> {
  const report = (progress: Partial<UploadProgress> & { percent: number; phase: UploadProgress['phase'] }) => {
    onProgress?.({
      fileId: progress.fileId ?? '',
      name: file.name,
      uploadedParts: progress.uploadedParts ?? 0,
      totalParts: progress.totalParts ?? 0,
      percent: progress.percent,
      phase: progress.phase,
      message: progress.message,
    })
  }

  report({ percent: 0, phase: 'presign' })
  const digest = await sha256Of(file)
  const presign = await postJson<PresignResponse>('/files/presign', {
    name: file.name,
    size: file.size,
    mime: file.type || '',
    sha256: digest,
  })

  // 断点续传：先问后端已经收到哪些片（刷新页面/断网重来都靠它）
  const state = await getJson<UploadStateView>(`/files/${encodeURIComponent(presign.fileId)}/upload`)
  const received = new Set(state.received)
  const pending = presign.parts.filter((part) => !received.has(part.partNumber))
  let uploaded = received.size
  report({
    fileId: presign.fileId,
    percent: Math.round((uploaded / presign.totalParts) * 100),
    phase: 'upload',
    uploadedParts: uploaded,
    totalParts: presign.totalParts,
  })

  const local = presign.mode === 'LOCAL'
  let cursor = 0
  const worker = async () => {
    while (cursor < pending.length) {
      const part = pending[cursor]
      cursor += 1
      const start = (part.partNumber - 1) * presign.partSize
      const blob = file.slice(start, Math.min(start + presign.partSize, file.size))
      await putPart(part, blob, local)
      uploaded += 1
      report({
        fileId: presign.fileId,
        percent: Math.round((uploaded / presign.totalParts) * 100),
        phase: 'upload',
        uploadedParts: uploaded,
        totalParts: presign.totalParts,
      })
    }
  }
  await Promise.all(Array.from({ length: Math.min(PART_CONCURRENCY, pending.length || 1) }, worker))

  report({
    fileId: presign.fileId,
    percent: 99,
    phase: 'complete',
    uploadedParts: presign.totalParts,
    totalParts: presign.totalParts,
  })
  const completed = await postJson<{ fileId: string; documentId: string }>('/files/complete', {
    fileId: presign.fileId,
    // ETag 由后端 listParts 自己取：浏览器读不到 CORS 未暴露的响应头，
    // 把"合并能不能成功"押在一个可选响应头上是脆的
    parts: presign.parts.map((part) => ({ partNumber: part.partNumber, etag: '' })),
  })
  report({
    fileId: presign.fileId,
    percent: 100,
    phase: 'done',
    uploadedParts: presign.totalParts,
    totalParts: presign.totalParts,
  })
  return { fileId: completed.fileId, documentId: completed.documentId }
}
