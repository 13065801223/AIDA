import { deleteJson, getJson, postJson, putJson, authHeaders } from '@/api/http'
import { apiUrl } from '@/api/runtime'

/** 任务清单一项（后端 status 是 PENDING / IN_PROGRESS / DONE / CANCELLED）。 */
export interface TodoItem {
  id: string
  title: string
  status: string
  note?: string | null
  seq?: number
  runId?: string | null
}

export interface BgTaskView {
  id: string
  runId: string | null
  sessionId: string | null
  command: string
  status: string
  exitCode: number | null
  startedAt: string
  endedAt: string | null
  /** 输出尾部：面板直接显示"当前跑到哪一行"，不用点开 */
  preview: string | null
}

export interface BgOutput {
  id: string
  status: string
  exitCode: number | null
  text: string
  totalChars: number
  offset: number
  truncated: boolean
  source: 'agent' | 'db'
}

export interface ScheduleView {
  id: string
  name: string
  cron: string
  prompt: string
  entry: string
  enabled: boolean
  sessionId: string | null
  nextRunAt: string | null
  lastRunAt: string | null
  lastRunId: string | null
  lastStatus: string | null
  createdAt: string
}

export interface ScheduleRequest {
  name?: string
  cron: string
  prompt: string
  enabled?: boolean
}

export function listTodos(sessionId: string): Promise<TodoItem[]> {
  return getJson<TodoItem[]>(`/sessions/${encodeURIComponent(sessionId)}/todos`)
}

export function listBgTasks(runId?: string, limit = 50): Promise<BgTaskView[]> {
  const query = new URLSearchParams()
  if (runId) {
    query.set('runId', runId)
  }
  query.set('limit', String(limit))
  return getJson<BgTaskView[]>(`/bg-tasks?${query.toString()}`)
}

export function getBgOutput(id: string, maxChars = 8000, offset = 0): Promise<BgOutput> {
  return getJson<BgOutput>(
    `/bg-tasks/${encodeURIComponent(id)}/output?maxChars=${maxChars}&offset=${offset}`,
  )
}

// ---------------------------------------------------------------- 定时任务

export function listSchedules(limit = 100): Promise<ScheduleView[]> {
  return getJson<ScheduleView[]>(`/schedules?limit=${limit}`)
}

export function createSchedule(body: ScheduleRequest): Promise<ScheduleView> {
  return postJson<ScheduleView>('/schedules', body)
}

export function updateSchedule(id: string, body: ScheduleRequest): Promise<ScheduleView> {
  return putJson<ScheduleView>(`/schedules/${encodeURIComponent(id)}`, body)
}

export function deleteSchedule(id: string): Promise<{ id: string; deleted: boolean }> {
  return deleteJson(`/schedules/${encodeURIComponent(id)}`)
}

export function toggleSchedule(id: string, enabled: boolean): Promise<ScheduleView> {
  return postJson<ScheduleView>(`/schedules/${encodeURIComponent(id)}/toggle?enabled=${enabled}`)
}

export function runScheduleNow(id: string): Promise<{ id: string; taskMessageId: string }> {
  return postJson(`/schedules/${encodeURIComponent(id)}/run`)
}

export function previewCron(cron: string): Promise<{ cron: string; next: string[] }> {
  return postJson('/schedules/preview', { cron })
}

/**
 * 直接订阅某个 run 的事件流（定时任务结果查看用）。
 *
 * <p>复用后端已有的 SSE 契约，不新开一条"定时任务专用"的通道：
 * 两种入口产生的是同一种 run，前端没必要为入口分叉。</p>
 */
export function openScheduleRunStream(
  runId: string,
  onEvent: (event: string, data: Record<string, unknown>) => void,
  onClose?: () => void,
): AbortController {
  const controller = new AbortController()
  void (async () => {
    try {
      const response = await fetch(apiUrl(`/runs/${encodeURIComponent(runId)}/events`), {
        headers: authHeaders({ Accept: 'text/event-stream' }),
        signal: controller.signal,
      })
      if (!response.ok || !response.body) {
        onClose?.()
        return
      }
      const reader = response.body.getReader()
      const decoder = new TextDecoder()
      let buffer = ''
      while (true) {
        const { value, done } = await reader.read()
        if (done) {
          break
        }
        buffer += decoder.decode(value, { stream: true })
        let index = buffer.indexOf('\n\n')
        while (index >= 0) {
          const frame = buffer.slice(0, index)
          buffer = buffer.slice(index + 2)
          let event = 'message'
          let data = ''
          for (const line of frame.split('\n')) {
            if (line.startsWith('event:')) {
              event = line.slice(6).trim()
            } else if (line.startsWith('data:')) {
              data += line.slice(5).trim()
            }
          }
          if (data) {
            try {
              onEvent(event, JSON.parse(data) as Record<string, unknown>)
            } catch {
              // 非法帧直接丢弃：不能因为一条坏数据把整条流打断
            }
          }
          index = buffer.indexOf('\n\n')
        }
      }
    } catch {
      // aborted / 网络错误都走 close
    } finally {
      onClose?.()
    }
  })()
  return controller
}
