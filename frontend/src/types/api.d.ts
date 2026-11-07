/// <reference types="vite/client" />

declare module '*.vue' {
  import type { DefineComponent } from 'vue'
  const component: DefineComponent<Record<string, unknown>, Record<string, unknown>, unknown>
  export default component
}

/** 后端统一响应体（SPEC §5.1） */
interface ApiResult<T> {
  code: number
  message: string
  data: T
  traceId: string
}

interface HealthData {
  status: string
  version: string
  time: string
}

interface SystemConfigData {
  appName: string
  version: string
  apiBase: string
  requestTimeout: number
  features: Record<string, boolean>
  sse: { heartbeatSec: number }
  echo: { charDelayMs: number }
}

interface EchoStarted {
  runId: string
}
