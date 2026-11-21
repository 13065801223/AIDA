import { uploadFile } from '@/files/upload'

/**
 * 聊天附件（M3.5 P0/P1）。
 *
 * 三件事：类型/大小校验、图片压缩、分片上传。
 *
 * 压缩放在前端是刻意的：手机截图动辄 3~8MB，直接上传会把 4 张图变成 30MB 流量，
 * 而模型看到的只是一张 2048 长的图。后端只做"校验上限"，不做转码——
 * Java 侧转码要么引 ImageIO 的坑（CMYK/EXIF），要么引一个图像库进 jar。
 */

export type AttachmentKind = 'image' | 'pdf' | 'docx' | 'xlsx'

export interface ChatAttachment {
  /** 本地唯一键（同一条消息里可能两个同名文件） */
  key: string
  kind: AttachmentKind
  name: string
  sizeBytes: number
  mime: string
  caption: string
  /** 上传成功后的服务端 fileId */
  fileId?: string
  /** 图片缩略图（本地 objectURL） */
  previewUrl?: string
  status: 'uploading' | 'ready' | 'error'
  percent: number
  error?: string
  /** 保留原始 File：失败重试要用，不能只留预览 */
  file?: File
}

export const MAX_ATTACHMENTS = 4
export const IMAGE_MAX_BYTES = 10 * 1024 * 1024
export const DOC_MAX_BYTES = 20 * 1024 * 1024

/** 压缩目标：最长边 2048、质量 0.8、体积 ≤1.5MB */
const MAX_EDGE = 2048
const TARGET_BYTES = 1.5 * 1024 * 1024
const START_QUALITY = 0.8

const IMAGE_EXT = new Set(['png', 'jpg', 'jpeg', 'webp'])
const DOC_EXT: Record<string, AttachmentKind> = { pdf: 'pdf', docx: 'docx', xlsx: 'xlsx' }

export function extensionOf(name: string): string {
  const dot = name.lastIndexOf('.')
  return dot < 0 ? '' : name.slice(dot + 1).toLowerCase()
}

export function kindOf(file: File): AttachmentKind | null {
  const ext = extensionOf(file.name)
  if (IMAGE_EXT.has(ext)) {
    return 'image'
  }
  return DOC_EXT[ext] ?? null
}

export function limitOf(kind: AttachmentKind): number {
  return kind === 'image' ? IMAGE_MAX_BYTES : DOC_MAX_BYTES
}

export function formatSize(bytes: number): string {
  if (bytes < 1024) {
    return `${bytes} B`
  }
  if (bytes < 1024 * 1024) {
    return `${(bytes / 1024).toFixed(0)} KB`
  }
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

/** 校验一个待加入的文件；不合格时返回中文原因（直接显示给用户）。 */
export function validate(file: File, current: number, visionAvailable: boolean): string | null {
  if (current >= MAX_ATTACHMENTS) {
    return `一条消息最多 ${MAX_ATTACHMENTS} 个附件`
  }
  const kind = kindOf(file)
  if (!kind) {
    return `不支持的附件类型：${extensionOf(file.name) || '未知'}（只支持图片 / PDF / Word / Excel）`
  }
  if (kind === 'image' && !visionAvailable) {
    return '当前模型不支持图片，请改用文档或在文字里描述'
  }
  if (file.size > limitOf(kind)) {
    return `${kind === 'image' ? '图片' : '文档'}上限 ${formatSize(limitOf(kind))}，该文件 ${formatSize(file.size)}`
  }
  return null
}

/**
 * 图片压缩：canvas 缩放 + JPEG 降质，逐步逼近 1.5MB。
 *
 * 已经足够小（≤1.5MB 且最长边 ≤2048）的图**不压**：为了省几百 KB
 * 把一张清晰的截图压糊，用户下次就不敢用这个功能了。
 */
export async function compressImage(file: File): Promise<File> {
  if (!file.type.startsWith('image/')) {
    return file
  }
  let bitmap: ImageBitmap
  try {
    bitmap = await createImageBitmap(file)
  } catch {
    // 浏览器解不了的格式（如某些 webp）：交给后端按原文件处理
    return file
  }
  const longest = Math.max(bitmap.width, bitmap.height)
  if (longest <= MAX_EDGE && file.size <= TARGET_BYTES) {
    bitmap.close?.()
    return file
  }
  const scale = Math.min(1, MAX_EDGE / longest)
  let width = Math.max(1, Math.round(bitmap.width * scale))
  let height = Math.max(1, Math.round(bitmap.height * scale))
  let quality = START_QUALITY
  let blob: Blob | null = null
  for (let round = 0; round < 6; round += 1) {
    const canvas = document.createElement('canvas')
    canvas.width = width
    canvas.height = height
    const context = canvas.getContext('2d')
    if (!context) {
      break
    }
    context.drawImage(bitmap, 0, 0, width, height)
    blob = await new Promise<Blob | null>((resolve) => canvas.toBlob(resolve, 'image/jpeg', quality))
    if (!blob || blob.size <= TARGET_BYTES) {
      break
    }
    // 先降质量，质量到底了再降分辨率
    if (quality > 0.5) {
      quality -= 0.1
    } else {
      width = Math.max(1, Math.round(width * 0.8))
      height = Math.max(1, Math.round(height * 0.8))
    }
  }
  bitmap.close?.()
  if (!blob) {
    return file
  }
  const base = file.name.replace(/\.[^.]+$/, '')
  return new File([blob], `${base}.jpg`, { type: 'image/jpeg' })
}

let counter = 0

/** 加入待发送列表：压缩 → 生成本地预览 → 开始上传。 */
export async function prepareAttachment(file: File): Promise<ChatAttachment> {
  const kind = kindOf(file)
  if (!kind) {
    throw new Error(`不支持的附件类型：${extensionOf(file.name) || '未知'}`)
  }
  const ready = kind === 'image' ? await compressImage(file) : file
  counter += 1
  return {
    key: `att-${Date.now()}-${counter}`,
    kind,
    name: ready.name,
    sizeBytes: ready.size,
    mime: ready.type || '',
    caption: '',
    file: ready,
    previewUrl: kind === 'image' ? URL.createObjectURL(ready) : undefined,
    status: 'uploading',
    percent: 0,
  }
}

/**
 * 上传（失败可重试）。
 *
 * 每次状态变化都通过 `onChange` 回传，由调用方**替换数组元素**而不是原地改字段：
 * 直接在原始对象上赋值不会触发 Vue 的依赖收集（ref 内部存的是原始数组，
 * 渲染读到的是代理），表现就是"进度条走完了，发送按钮却一直是灰的"。
 */
export async function uploadAttachment(
  attachment: ChatAttachment,
  onChange: (patch: Partial<ChatAttachment>) => void,
): Promise<void> {
  if (!attachment.file) {
    onChange({ status: 'error', error: '原始文件已丢失，请重新选择' })
    return
  }
  onChange({ status: 'uploading', error: undefined, percent: 0 })
  try {
    const result = await uploadFile(attachment.file, (progress) => {
      onChange({ percent: progress.percent })
    }, 'CHAT')
    onChange({
      fileId: result.fileId,
      sizeBytes: attachment.file.size,
      status: 'ready',
      percent: 100,
    })
  } catch (error) {
    onChange({
      status: 'error',
      percent: 0,
      error: error instanceof Error ? error.message : String(error),
    })
  }
}

export function revoke(attachment: ChatAttachment): void {
  if (attachment.previewUrl) {
    URL.revokeObjectURL(attachment.previewUrl)
  }
}
