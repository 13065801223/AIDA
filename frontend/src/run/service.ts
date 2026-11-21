import type { ApprovalView, MessageAttachment, MessageView } from './api'
import type { RunEvent } from './sse'
import type { TodoItem } from '@/task/api'
import type { Citation } from '@/knowledge/api'

/**
 * 展示用附件：历史消息只有元数据（服务端不重发字节），
 * 刚发送的本地消息还带着 blob 预览，所以多一个可选字段。
 */
export type DisplayAttachment = MessageAttachment & { previewUrl?: string }

/** 聊天时间线里的一格：消息气泡 / 工具卡片 / 一行状态提示。 */
export type ChatItem =
  | {
      kind: 'notice'
      key: string
      text: string
      level: 'error' | 'info'
    }
  | {
      kind: 'message'
      key: string
      role: 'user' | 'assistant'
      content: string
      streaming: boolean
      createdAt?: string
      /** 这条回答属于哪次 run：引用（出处）按 runId 关联 */
      runId?: string
      /** 用户消息带的附件（图片缩略图 / 文档标签） */
      attachments?: DisplayAttachment[]
    }
  | {
      kind: 'tool'
      key: string
      toolCallId: string
      name: string
      input: Record<string, unknown>
      level: string
      status: 'running' | 'ok' | 'failed' | 'denied' | 'mismatch'
      preview?: string
      errorCode?: string
      truncated?: boolean
      bytes?: number
      durationMs?: number
      reason?: string
    }

export interface EventEffect {
  /** 变更后的时间线；没改动时返回原数组引用（store 直接赋值即可） */
  items: ChatItem[]
  approval?: ApprovalView
  runStatus?: string
  error?: string
  finished?: boolean
  /** 模型提交的新清单（覆盖式） */
  todos?: TodoItem[]
  /** 新出现的后台任务：store 据此刷新列表 */
  bgStarted?: { id: string; command: string }
  /** 检索到的引用（出处）：按 runId 落到 store，回答下方展示 */
  citations?: { runId: string; items: Citation[] }
}

/** 历史消息 → 时间线。只回放 user/assistant 文本，工具卡片不重放（明细在审计里）。 */
export function itemsFromMessages(messages: MessageView[]): ChatItem[] {
  const items: ChatItem[] = []
  for (const message of messages) {
    if (message.role !== 'user' && message.role !== 'assistant') {
      continue
    }
    items.push({
      kind: 'message',
      key: `m-${message.id}`,
      role: message.role,
      content: message.content,
      streaming: false,
      createdAt: message.createdAt,
      runId: message.runId ?? undefined,
      attachments: message.attachments?.length ? message.attachments : undefined,
    })
  }
  return items
}

function patchMessage(
  items: ChatItem[],
  messageId: string,
  patch: (item: Extract<ChatItem, { kind: 'message' }>) => void,
  runId?: string,
): ChatItem[] {
  const key = `m-${messageId}`
  let found = false
  const next = items.map((item) => {
    if (item.kind === 'message' && item.key === key) {
      found = true
      const clone = { ...item }
      patch(clone)
      return clone
    }
    return item
  })
  if (!found) {
    const created: ChatItem = {
      kind: 'message',
      key,
      role: 'assistant',
      content: '',
      streaming: true,
      runId,
    }
    patch(created as Extract<ChatItem, { kind: 'message' }>)
    next.push(created)
  }
  return next
}

function patchTool(items: ChatItem[], toolCallId: string, patch: (item: Extract<ChatItem, { kind: 'tool' }>) => void): ChatItem[] {
  return items.map((item) => {
    if (item.kind === 'tool' && item.toolCallId === toolCallId) {
      const clone = { ...item }
      patch(clone)
      return clone
    }
    return item
  })
}

/**
 * 事件 → 时间线的纯函数。
 *
 * 保持纯函数是为了可测：所有 UI 状态变化都能用一条事件断言出来，
 * store 只负责"调用它 + 保存结果"。
 */
export function applyRunEvent(items: ChatItem[], event: RunEvent, runId?: string): EventEffect {
  const data = event.data

  switch (event.event) {
    case 'message.start': {
      const messageId = String(data.messageId ?? '')
      if (!messageId) {
        return { items }
      }
      return { items: patchMessage(items, messageId, () => undefined, runId) }
    }

    case 'message.delta': {
      const messageId = String(data.messageId ?? '')
      const delta = String(data.delta ?? '')
      if (!messageId || !delta) {
        return { items }
      }
      return {
        items: patchMessage(
          items,
          messageId,
          (item) => {
            item.content += delta
            item.streaming = true
          },
          runId,
        ),
      }
    }

    case 'message.end': {
      const messageId = String(data.messageId ?? '')
      if (!messageId) {
        return { items }
      }
      return {
        items: patchMessage(
          items,
          messageId,
          (item) => {
            item.streaming = false
          },
          runId,
        ),
      }
    }

    case 'kb.citations': {
      const eventRunId = String(data.runId ?? runId ?? '')
      const raw = Array.isArray(data.items) ? (data.items as Citation[]) : []
      if (!eventRunId || raw.length === 0) {
        return { items }
      }
      return { items, citations: { runId: eventRunId, items: raw } }
    }

    case 'tool.start': {
      const toolCallId = String(data.toolCallId ?? '')
      if (!toolCallId) {
        return { items }
      }
      const exists = items.some((item) => item.kind === 'tool' && item.toolCallId === toolCallId)
      if (exists) {
        return { items }
      }
      return {
        items: [
          ...items,
          {
            kind: 'tool',
            key: `t-${toolCallId}`,
            toolCallId,
            name: String(data.name ?? ''),
            input: (data.input as Record<string, unknown>) ?? {},
            level: String(data.level ?? 'CONFIRM'),
            status: 'running',
            reason: data.reason ? String(data.reason) : undefined,
          },
        ],
      }
    }

    case 'tool.output': {
      const toolCallId = String(data.toolCallId ?? '')
      return {
        items: patchTool(items, toolCallId, (item) => {
          item.preview = String(data.preview ?? '')
          item.truncated = Boolean(data.truncated)
          item.bytes = Number(data.bytes ?? 0)
          item.errorCode = data.errorCode ? String(data.errorCode) : undefined
          if (data.ok === false) {
            item.status = 'failed'
          }
        }),
      }
    }

    case 'tool.end': {
      const toolCallId = String(data.toolCallId ?? '')
      const status = String(data.status ?? '')
      return {
        items: patchTool(items, toolCallId, (item) => {
          item.durationMs = Number(data.durationMs ?? 0)
          if (status === 'DENIED') {
            item.status = 'denied'
          } else if (status === 'APPROVAL_MISMATCH') {
            item.status = 'mismatch'
          } else if (status === 'FAILED') {
            item.status = 'failed'
          } else {
            item.status = 'ok'
          }
        }),
      }
    }

    case 'tool.approval_required': {
      const approvalId = String(data.approvalId ?? '')
      if (!approvalId) {
        return { items }
      }
      return {
        items,
        approval: {
          approvalId,
          runId: String(data.runId ?? ''),
          toolCallId: String(data.toolCallId ?? ''),
          toolName: String(data.toolName ?? ''),
          level: 'CONFIRM',
          reason: String(data.reason ?? ''),
          input: (data.input as Record<string, unknown>) ?? {},
          inputDigest: String(data.inputDigest ?? ''),
          status: 'PENDING',
          entry: 'WEB',
          expiresAt: Number(data.expiresAt ?? 0),
        },
      }
    }

    case 'run.status': {
      return { items, runStatus: String(data.status ?? 'RUNNING') }
    }

    case 'todo.updated': {
      // 清单是覆盖式提交：直接用事件里的数组替换，不做增量合并
      const todos = Array.isArray(data.items) ? (data.items as TodoItem[]) : []
      return { items, todos }
    }

    case 'bg.start': {
      const id = String(data.bgTaskId ?? '')
      if (!id) {
        return { items }
      }
      return { items, bgStarted: { id, command: String(data.command ?? '') } }
    }

    case 'run.completed': {
      return { items, runStatus: 'COMPLETED', finished: true }
    }

    case 'run.failed': {
      const runId = String(data.runId ?? '')
      const text = `${data.code ?? 'RUN_FAILED'}：${data.message ?? 'run 失败'}`
      // 失败必须留在对话里：只弹顶部 alert 的话，一滚就看不见了，用户只会觉得"没反应"
      const key = `n-${runId}`
      const already = items.some((item) => item.key === key)
      return {
        items: already ? items : [...items, { kind: 'notice', key, text, level: 'error' }],
        runStatus: 'FAILED',
        error: text,
        finished: true,
      }
    }

    default:
      return { items }
  }
}

/** 本地失败（还没建出 run 就挂了）也要在对话里留一行。 */
export function localNotice(text: string, level: 'error' | 'info' = 'error'): ChatItem {
  return { kind: 'notice', key: `n-local-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`, text, level }
}

/** 工具卡片上展示的"命令/路径"摘要，按工具名取最有信息量的那个参数。 */
export function toolSummary(name: string, input: Record<string, unknown>): string {
  const pick = (...keys: string[]): string => {
    for (const key of keys) {
      const value = input[key]
      if (typeof value === 'string' && value.trim()) {
        return value.trim()
      }
    }
    return ''
  }
  switch (name) {
    case 'bash':
      return pick('command')
    case 'read_file':
    case 'write_file':
    case 'edit_file':
    case 'list_dir':
      return pick('path')
    case 'glob':
      return pick('pattern')
    case 'open_app':
    case 'close_app':
      return pick('name_or_path', 'name_or_pid')
    case 'clipboard_set':
      return pick('content')
    default:
      return ''
  }
}
