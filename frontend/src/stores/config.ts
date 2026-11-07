import { defineStore } from 'pinia'
import { loadAppConfig, type AppConfig } from '@/api/config'
import { setRuntimeConfig } from '@/api/runtime'

/**
 * 运行期配置 store：启动时一次性加载 public/config.json，
 * 并把 apiBase / timeout 注入到 api 层（前端任何地方都不再自己拼主机名）。
 */
export const useConfigStore = defineStore('app-config', {
  state: () => ({
    config: null as AppConfig | null,
    source: 'default' as 'remote' | 'default',
    error: '',
    ready: false,
  }),

  getters: {
    appName: (state): string => state.config?.appName ?? 'AIDA',
    apiBase: (state): string => state.config?.apiBase ?? '',
    heartbeatSec: (state): number => state.config?.sse.heartbeatSec ?? 15,
  },

  actions: {
    async init() {
      const result = await loadAppConfig()
      this.config = result.config
      this.source = result.source
      this.error = result.error ?? ''
      setRuntimeConfig(result.config.apiBase, result.config.requestTimeout)
      this.ready = true
    },
  },
})
