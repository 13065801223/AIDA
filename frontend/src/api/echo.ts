import { fetchEventSource } from '@microsoft/fetch-event-source'
import { authHeaders, postJson } from './http'
import { apiUrl } from './runtime'

export interface EchoEvent {
  id?: string
  event: string
  data: Record<string, unknown>
}

export interface EchoHandlers {
  onEvent: (event: EchoEvent) => void
  onClose?: () => void
  onError?: (error: unknown) => void
}

/** POST /echo -> {runId} */
export function startEcho(text: string): Promise<EchoStarted> {
  return postJson<EchoStarted>('/echo', { text })
}

/**
 * 订阅回显事件流。
 *
 * 用 @microsoft/fetch-event-source 而不是原生 EventSource：后者不支持自定义头，
 * 也无法在重连时显式带上 lastEventId（SPEC §3.1）。
 */
export function openEchoStream(runId: string, handlers: EchoHandlers, lastEventId = 0): AbortController {
  const controller = new AbortController()
  const url = apiUrl(`/echo/${encodeURIComponent(runId)}/stream?lastEventId=${lastEventId}`)

  fetchEventSource(url, {
    method: 'GET',
    headers: authHeaders({ Accept: 'text/event-stream' }),
    signal: controller.signal,
    // 页面切走时不中断，避免 stream 被浏览器挂起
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
      // 抛出后库会停止重连，M0 不需要自动重连（续传在 M1 和会话一起做）
      throw error
    },
  }).catch((error) => {
    handlers.onError?.(error)
  })

  return controller
}
