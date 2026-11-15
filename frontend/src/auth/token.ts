/**
 * 令牌存取（最小实现）。
 *
 * 只存 access token：M1 的 refresh 还没接（SPEC §8.3 的 refresh 在 M5 RBAC 落地），
 * 过期就重新登录。放 localStorage 而不是 cookie，是为了让"有没有登录"这件事
 * 在前端可判定；XSS 风险由"不使用 v-html 渲染模型输出"来控制。
 */
const KEY = 'aida.access-token'

export function getToken(): string {
  return localStorage.getItem(KEY) ?? ''
}

export function setToken(token: string): void {
  localStorage.setItem(KEY, token)
}

export function clearToken(): void {
  localStorage.removeItem(KEY)
}

export function hasToken(): boolean {
  return !!getToken()
}
