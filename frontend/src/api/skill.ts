import { deleteJson, getJson, postJson, putJson } from './http'

/**
 * 技能库（M5-P2 续）。
 *
 * 正文与脚本一起提交；脚本落盘由 agent 在 `load_skill` 时完成（它才知道自己的数据目录）。
 */
export interface SkillFile {
  path: string
  content: string
}

export interface SkillView {
  id: string
  name: string
  description: string
  enabled: boolean
  version: number
  source: string
  files: string[]
  contentPreview: string
  contentLength: number
  createdAt: string
  updatedAt: string
}

export interface SkillFull {
  id?: string
  name: string
  description: string
  content: string
  files: SkillFile[]
  version?: number
}

export interface SkillDraft {
  name?: string
  description?: string
  content?: string
  files?: SkillFile[]
  enabled?: boolean
}

export const listSkills = () => getJson<SkillView[]>('/skills')
export const getSkill = (id: string) => getJson<SkillFull>(`/skills/${id}`)
export const createSkill = (body: SkillDraft) => postJson<SkillView>('/skills', body)
export const updateSkill = (id: string, body: SkillDraft) =>
  putJson<SkillView>(`/skills/${id}`, body)
export const setSkillEnabled = (id: string, enabled: boolean) =>
  putJson<SkillView>(`/skills/${id}/enabled`, { enabled })
export const removeSkill = (id: string) => deleteJson<void>(`/skills/${id}`)
