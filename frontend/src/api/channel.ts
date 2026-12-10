import { deleteJson, getJson, postJson, putJson } from './http'

export interface ChannelStatus {
  enabled: boolean
  displayName: string
  /** UP / DOWN / DISABLED：DOWN 只是 sidecar 没起，不代表 AIDA 不可用 */
  gatewayStatus: string
  gatewayUrl: string
  rateLimitPerMinute: number
  chunkSize: number
}

export interface ChannelMessage {
  id: string
  channel: string
  peerId: string
  direction: string
  status: string
  preview: string
  runId?: string
  createdAt: string
}

export interface ChannelAccount {
  id: string
  channel: string
  externalId: string
  displayName: string
  pinSet: boolean
  enabled: boolean
  /** STRICT=每次都要口令 / TRUSTED=自动批准并审计 / READONLY=拒绝 CONFIRM */
  permissionMode: string
  createdAt: string
}

export const getChannelStatus = () => getJson<ChannelStatus>('/channels/status')

export const listChannelMessages = (channel?: string, limit = 50) =>
  getJson<ChannelMessage[]>(
    `/channels/messages?limit=${limit}${channel ? `&channel=${channel}` : ''}`,
  )

export const listChannelAccounts = () => getJson<ChannelAccount[]>('/channels/accounts')

export const registerChannelAccount = (body: {
  channel: string
  externalId: string
  displayName?: string
}) => postJson<ChannelAccount>('/channels/accounts', body)

export const setChannelPin = (id: string, pin: string) =>
  putJson<void>(`/channels/accounts/${id}/pin`, { pin })

export const setChannelPermission = (id: string, mode: string) =>
  putJson<ChannelAccount>(`/channels/accounts/${id}/permission`, { mode })

export const removeChannelAccount = (id: string) =>
  deleteJson<void>(`/channels/accounts/${id}`)

export interface OpenClawStatus {
  stateDir: string
  configPath: string
  configExists: boolean
  configured: boolean
  wechatPeer: string
  qqPeer: string
  gatewayCmd: string
  gatewayCmdExists: boolean
}

export function getOpenClawStatus(stateDir?: string): Promise<OpenClawStatus> {
  return getJson<OpenClawStatus>(
    `/channels/openclaw/status${stateDir ? `?stateDir=${encodeURIComponent(stateDir)}` : ''}`,
  )
}

export function configureOpenClaw(body: {
  stateDir?: string
  wechatPeer?: string
  qqPeer?: string
}): Promise<{ configPath: string; backupPath: string; tokenPath: string }> {
  return postJson('/channels/openclaw/configure', body)
}

export function startOpenClaw(stateDir?: string): Promise<boolean> {
  return postJson<boolean>('/channels/openclaw/start', { stateDir })
}
