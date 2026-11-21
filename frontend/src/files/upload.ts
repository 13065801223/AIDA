import { postJson, getJson, authHeaders } from '@/api/http'
import { apiUrl } from '@/api/runtime'

/**
 * 分片直传（SPEC §12.1）——知识库与聊天附件共用。
 *
 * 上传形状与用途无关：presign → 续传点 → 3 路并行分片 → complete。
 * 区别只在 `purpose`：KB 会在 complete 时建文档并投递解析，CHAT 只登记附件草稿。
 * 把它抽出来的原因很实际：聊天再抄一遍 130 行分片逻辑，两处早晚会不一致
 * （重试次数、并发数、ETag 处理任何一处漂移，都会变成"只有某个入口传不上大文件"）。
 */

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

export interface UploadResult {
  fileId: string
  /** 只有 KB 用途才有文档 id；聊天附件为 null。 */
  documentId: string | null
}

/** 同时上传几片：3 路是"跑满带宽"与"不把浏览器连接池占死"的折中。 */
const PART_CONCURRENCY = 3
const PART_RETRY = 2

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
 * @param purpose KB（默认，进知识库）| CHAT（聊天附件）
 */
export async function uploadFile(
  file: File,
  onProgress?: (progress: UploadProgress) => void,
  purpose: 'KB' | 'CHAT' = 'KB',
): Promise<UploadResult> {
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
    purpose,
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
  const completed = await postJson<{ fileId: string; documentId: string | null }>('/files/complete', {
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
  return { fileId: completed.fileId, documentId: completed.documentId ?? null }
}
