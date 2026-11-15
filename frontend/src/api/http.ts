import { apiUrl, getRequestTimeout } from './runtime'
import { clearToken, getToken } from '@/auth/token'

export class ApiError extends Error {
  readonly code: number
  readonly traceId: string

  constructor(message: string, code: number, traceId = '') {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.traceId = traceId
  }
}

/** 统一注入 Authorization：令牌只放内存 + localStorage，不放 cookie（XSS 面更小）。 */
export function authHeaders(extra: Record<string, string> = {}): Record<string, string> {
  const token = getToken()
  return token ? { ...extra, Authorization: `Bearer ${token}` } : extra
}

async function unwrap<T>(response: Response): Promise<T> {
  let payload: ApiResult<T> | null = null
  try {
    payload = (await response.json()) as ApiResult<T>
  } catch {
    payload = null
  }

  if (response.status === 401) {
    // 令牌过期：清掉本地凭证，路由守卫把用户送回登录页
    clearToken()
  }

  if (!response.ok) {
    throw new ApiError(
      payload?.message ?? `HTTP ${response.status}`,
      payload?.code ?? response.status,
      payload?.traceId ?? '',
    )
  }
  if (!payload) {
    throw new ApiError('响应不是合法的 JSON', -1)
  }
  if (payload.code !== 0) {
    throw new ApiError(payload.message, payload.code, payload.traceId)
  }
  return payload.data
}

export async function getJson<T>(path: string, timeoutMs = getRequestTimeout()): Promise<T> {
  const response = await fetch(apiUrl(path), {
    method: 'GET',
    headers: authHeaders({ Accept: 'application/json' }),
    signal: AbortSignal.timeout(timeoutMs),
  })
  return unwrap<T>(response)
}

async function sendJson<T>(
  method: string,
  path: string,
  body?: unknown,
  timeoutMs = getRequestTimeout(),
): Promise<T> {
  const response = await fetch(apiUrl(path), {
    method,
    headers: authHeaders({ 'Content-Type': 'application/json', Accept: 'application/json' }),
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(timeoutMs),
  })
  return unwrap<T>(response)
}

export function postJson<T>(path: string, body?: unknown, timeoutMs?: number): Promise<T> {
  return sendJson<T>('POST', path, body, timeoutMs)
}

export function putJson<T>(path: string, body?: unknown, timeoutMs?: number): Promise<T> {
  return sendJson<T>('PUT', path, body, timeoutMs)
}

export function deleteJson<T>(path: string, timeoutMs?: number): Promise<T> {
  return sendJson<T>('DELETE', path, undefined, timeoutMs)
}
