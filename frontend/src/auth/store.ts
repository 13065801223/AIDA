import { defineStore } from 'pinia'
import { login as loginApi, type LoginResponse } from './api'
import { clearToken, getToken, setToken } from './token'

const USER_KEY = 'aida.user'

function readUser(): LoginResponse['user'] | null {
  const raw = localStorage.getItem(USER_KEY)
  if (!raw) {
    return null
  }
  try {
    return JSON.parse(raw) as LoginResponse['user']
  } catch {
    return null
  }
}

export const useAuthStore = defineStore('auth', {
  state: () => ({
    user: readUser(),
    loading: false,
    error: '',
  }),

  getters: {
    loggedIn: (state): boolean => !!getToken() && !!state.user,
    displayName: (state): string => state.user?.displayName || state.user?.username || '未登录',
    userId: (state): string => state.user?.userId || '',
    /** 只有 server 多用户模式才显示"账号"入口（桌面版单用户没有登录入口可用） */
    multiUser: (state): boolean => state.user?.multiUser === true,
    isAdmin: (state): boolean => state.user?.role === 'ADMIN',
  },

  actions: {
    async login(username: string, password: string) {
      this.loading = true
      this.error = ''
      try {
        const result = await loginApi(username, password)
        setToken(result.accessToken)
        this.user = result.user
        localStorage.setItem(USER_KEY, JSON.stringify(result.user))
        return true
      } catch (error) {
        this.error = error instanceof Error ? error.message : String(error)
        return false
      } finally {
        this.loading = false
      }
    },

    logout() {
      clearToken()
      localStorage.removeItem(USER_KEY)
      this.user = null
    },
  },
})
