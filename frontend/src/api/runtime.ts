/**
 * 运行期请求上下文：apiBase 只能来自 config.json（经 Pinia 注入），
 * 这里只做只读缓存，禁止任何默认主机名。
 */

let currentApiBase = ''
let currentTimeout = 30000

export function setRuntimeConfig(apiBase: string, requestTimeout: number): void {
  currentApiBase = apiBase ?? ''
  currentTimeout = requestTimeout > 0 ? requestTimeout : 30000
}

export function getRequestTimeout(): number {
  return currentTimeout
}

export function apiUrl(path: string): string {
  const base = currentApiBase.replace(/\/+$/, '')
  const suffix = path.startsWith('/') ? path : `/${path}`
  if (!base) {
    console.warn('[AIDA] apiBase 为空，请求可能打到错误地址；请检查 public/config.json')
  }
  return `${base}${suffix}`
}
