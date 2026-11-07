import { apiUrl, getRequestTimeout } from './runtime'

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

async function unwrap<T>(response: Response): Promise<T> {
  let payload: ApiResult<T> | null = null
  try {
    payload = (await response.json()) as ApiResult<T>
  } catch {
    payload = null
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
    headers: { Accept: 'application/json' },
    signal: AbortSignal.timeout(timeoutMs),
  })
  return unwrap<T>(response)
}

export async function postJson<T>(
  path: string,
  body: unknown,
  timeoutMs = getRequestTimeout(),
): Promise<T> {
  const response = await fetch(apiUrl(path), {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(timeoutMs),
  })
  return unwrap<T>(response)
}
