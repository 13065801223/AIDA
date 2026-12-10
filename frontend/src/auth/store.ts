import { defineStore } from 'pinia'
import { deviceLogin, login as loginApi, logout as logoutApi, setupAdmin, type LoginResponse } from './api'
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
    async login(username: string, password: string, remember = true) {
      this.loading = true
      this.error = ''
      try {
        this.apply(await loginApi(username, password, remember))
        return true
      } catch (error) {
        this.error = error instanceof Error ? error.message : String(error)
        return false
      } finally {
        this.loading = false
      }
    },

    /** 首次初始化：建管理员 + 直接登录 + 记住本设备 */
    async setupAdmin(username: string, password: string, displayName: string) {
      this.loading = true
      this.error = ''
      try {
        this.apply(await setupAdmin(username, password, displayName))
        return true
      } catch (error) {
        this.error = error instanceof Error ? error.message : String(error)
        return false
      } finally {
        this.loading = false
      }
    },

    /**
     * 静默登录：本机凭据（device.token）+ 硬件指纹换 JWT。
     * 没有凭据是正常状态，返回 false 由路由守卫送去登录页。
     */
    async tryDeviceLogin(): Promise<boolean> {
      if (getToken()) {
        return true
      }
      try {
        this.apply(await deviceLogin())
        return true
      } catch {
        return false
      }
    },

    apply(result: LoginResponse) {
      setToken(result.accessToken)
      this.user = result.user
      localStorage.setItem(USER_KEY, JSON.stringify(result.user))
    },

    async logout() {
      try {
        await logoutApi()
      } catch {
        // 令牌已过期/网络异常也要清本地：退出登录不能"失败就退不出去"
      }
      clearToken()
      localStorage.removeItem(USER_KEY)
      this.user = null
    },
  },
})
