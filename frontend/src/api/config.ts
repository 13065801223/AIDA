/**
 * 运行期配置加载器：只有 public/config.json 决定 apiBase。
 *
 * 部署到不同环境时替换 config.json 即可，不需要重新 build（SPEC §10.3）。
 * 取不到就退回内置默认值，并在控制台显式告警 —— 绝不静默失败。
 */

export interface AppConfig {
  appName: string
  apiBase: string
  requestTimeout: number
  features: Record<string, boolean>
  sse: {
    heartbeatSec: number
  }
}

/** 与 public/config.json 保持一致的兜底值；apiBase 用相对路径，避免任何主机名。 */
const DEFAULT_CONFIG: AppConfig = {
  appName: 'AIDA',
  apiBase: '/api/v1',
  requestTimeout: 30000,
  features: {},
  sse: { heartbeatSec: 15 },
}

export interface LoadResult {
  config: AppConfig
  source: 'remote' | 'default'
  error?: string
}

const CONFIG_PATH = '/config.json'

export async function loadAppConfig(): Promise<LoadResult> {
  try {
    const response = await fetch(CONFIG_PATH, { cache: 'no-store' })
    if (!response.ok) {
      throw new Error(`HTTP ${response.status}`)
    }
    const raw = (await response.json()) as Partial<AppConfig>
    return {
      source: 'remote',
      config: {
        ...DEFAULT_CONFIG,
        ...raw,
        features: { ...DEFAULT_CONFIG.features, ...(raw.features ?? {}) },
        sse: { ...DEFAULT_CONFIG.sse, ...(raw.sse ?? {}) },
      },
    }
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error)
    console.warn(`[AIDA] 加载 ${CONFIG_PATH} 失败（${message}），已退回内置默认配置`)
    return { config: { ...DEFAULT_CONFIG }, source: 'default', error: message }
  }
}
