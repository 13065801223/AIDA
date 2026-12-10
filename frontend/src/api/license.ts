import { getJson, postJson } from './http'

/**
 * 授权（M5-P6）。
 *
 * 后端默认关闭授权模块：`enabled=false` 时状态恒为已授权，
 * 页面只展示指纹与"未启用"，不制造"为什么没激活"的困惑。
 */
export interface LicenseStatus {
  enabled: boolean
  licensed: boolean
  readOnly: boolean
  fingerprint: string
  licensee: string
  expiresAt: string
  features: string[]
  reason: 'OK' | 'DISABLED' | 'NO_LICENSE' | 'EXPIRED' | 'FINGERPRINT_MISMATCH' | 'INVALID'
}

export function getLicense(): Promise<LicenseStatus> {
  return getJson<LicenseStatus>('/license')
}

export function activateLicense(license: string): Promise<LicenseStatus> {
  return postJson<LicenseStatus>('/license/activate', { license })
}

export function deactivateLicense(): Promise<LicenseStatus> {
  return postJson<LicenseStatus>('/license/deactivate')
}

export const REASON_LABELS: Record<LicenseStatus['reason'], string> = {
  OK: '已授权',
  DISABLED: '未启用授权模块',
  NO_LICENSE: '未激活',
  EXPIRED: '授权已过期',
  FINGERPRINT_MISMATCH: '与本机硬件不符',
  INVALID: '授权码无效',
}
