import { fetchEventSource } from '@microsoft/fetch-event-source'
import { apiUrl } from '@/api/runtime'
import { authHeaders } from '@/api/http'

export interface RunEvent {
  id?: string
  event: string
  data: Record<string, unknown>
}

export interface RunStreamHandlers {
  onEvent: (event: RunEvent) => void
  onClose?: () => void
  onError?: (error: unknown) => void
}

/**
 * 订阅 run 事件流（SPEC §5.2）。
 *
 * 用 `@microsoft/fetch-event-source` 而不是原生 EventSource：
 * 前者能带 Authorization 头与 lastEventId，后者都不能。
 *
 * `lastEventId` 的语义是"我已经收到 seq <= lastEventId 的事件"，服务端从其**之后**
 * 补发再切实时流——所以刷新页面后不会重复渲染已落库的文本。
 */
export function openRunStream(
  runId: string,
  lastEventId: number,
  handlers: RunStreamHandlers,
  signal?: AbortSignal,
): AbortController {
  const controller = new AbortController()
  if (signal) {
    if (signal.aborted) {
      controller.abort()
    } else {
      signal.addEventListener('abort', () => controller.abort(), { once: true })
    }
  }

  const url = apiUrl(`/runs/${encodeURIComponent(runId)}/events?lastEventId=${Math.max(0, lastEventId)}`)

  fetchEventSource(url, {
    method: 'GET',
    headers: authHeaders({ Accept: 'text/event-stream' }),
    signal: controller.signal,
    openWhenHidden: true,
    async onopen(response) {
      const contentType = response.headers.get('content-type') ?? ''
      if (response.ok && contentType.includes('text/event-stream')) {
        return
      }
      throw new Error(`SSE 连接失败：HTTP ${response.status}`)
    },
    onmessage(message) {
      if (!message.event) {
        return
      }
      let data: Record<string, unknown> = {}
      if (message.data) {
        try {
          data = JSON.parse(message.data) as Record<string, unknown>
        } catch {
          data = { raw: message.data }
        }
      }
      handlers.onEvent({ id: message.id, event: message.event, data })
    },
    onclose() {
      handlers.onClose?.()
    },
    onerror(error) {
      handlers.onError?.(error)
      // 抛出让库停止自动重连：run 结束后重连只会拿到心跳
      throw error
    },
  }).catch((error) => {
    handlers.onError?.(error)
  })

  return controller
}
