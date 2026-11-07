import { getJson } from './http'

/** 连通性指示灯用：免鉴权、轻量。 */
export function fetchHealth(): Promise<HealthData> {
  return getJson<HealthData>('/system/health', 5000)
}

/** 服务端下发的非敏感配置，用于校验前端的 config.json 是否生效。 */
export function fetchServerConfig(): Promise<SystemConfigData> {
  return getJson<SystemConfigData>('/system/config', 5000)
}
