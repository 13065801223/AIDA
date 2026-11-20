import { defineStore } from 'pinia'
import {
  cancelRun,
  createSession,
  decideApproval,
  deleteSession,
  getRun,
  listMessages,
  listPendingApprovals,
  listSessions,
  sendMessage,
  type ApprovalView,
  type SessionView,
} from './api'
import { ApiError } from '@/api/http'
import { applyRunEvent, itemsFromMessages, localNotice, type ChatItem } from './service'
import { openRunStream } from './sse'
import { listBgTasks, listTodos, type BgTaskView, type TodoItem } from '@/task/api'

type RunStatus = 'IDLE' | 'RUNNING' | 'WAITING_APPROVAL' | 'COMPLETED' | 'FAILED'

/**
 * 当前会话只在**本标签页**记：刷新能恢复，新窗口/新标签页天然是空的 → 新建会话。
 * 用 localStorage 会让"新窗口"继承上一窗口的会话，正是之前那个困惑的来源。
 */
const CURRENT_SESSION_KEY = 'aida.currentSession'

export const useChatStore = defineStore('chat', {
  state: () => ({
    sessions: [] as SessionView[],
    currentSessionId: '',
    items: [] as ChatItem[],
    runStatus: 'IDLE' as RunStatus,
    currentRunId: '',
    lastSeq: 0,
    approval: null as ApprovalView | null,
    error: '',
    // 最近一次失败的业务错误码（50003 = 未配置模型），UI 据此给出"去设置"的入口
    errorCode: 0,
    sending: false,
    loadingHistory: false,
    // M2：任务面板（清单 / 后台任务 / 时间线共用一列）
    todos: [] as TodoItem[],
    bgTasks: [] as BgTaskView[],
    panelOpen: true,
    panelTab: 'todos' as 'todos' | 'bg' | 'timeline',
    // SSE 句柄不放响应式数据（AbortController 不可序列化），但 pinia 的 state 是最省事的位置
    streamController: null as AbortController | null,
  }),

  getters: {
    busy: (state): boolean => state.runStatus === 'RUNNING' || state.sending,
    currentSession: (state): SessionView | undefined =>
      state.sessions.find((s) => s.id === state.currentSessionId),
    todoProgress: (state): { done: number; total: number } => ({
      done: state.todos.filter((item) => item.status === 'DONE').length,
      total: state.todos.length,
    }),
    /** 运行时间线：工具卡片按出现顺序，够用且不额外造数据 */
    timeline: (state): Extract<ChatItem, { kind: 'tool' }>[] =>
      state.items.filter((item): item is Extract<ChatItem, { kind: 'tool' }> => item.kind === 'tool'),
  },

  actions: {
    // ---------------------------------------------------------------- 会话
    async loadSessions() {
      this.sessions = await listSessions()
      if (this.currentSessionId) {
        return
      }
      // 只恢复本标签页上次打开的会话；没有就留空，由页面新建
      const remembered = sessionStorage.getItem(CURRENT_SESSION_KEY)
      if (remembered && this.sessions.some((session) => session.id === remembered)) {
        await this.openSession(remembered)
      }
    },

    async newSession() {
      const created = await createSession()
      this.sessions = [created, ...this.sessions]
      this.currentSessionId = created.id
      sessionStorage.setItem(CURRENT_SESSION_KEY, created.id)
      this.items = []
      this.runStatus = 'IDLE'
      this.currentRunId = ''
      this.lastSeq = 0
      this.approval = null
      this.error = ''
      this.todos = []
      this.bgTasks = []
      return created.id
    },

    async openSession(sessionId: string) {
      this.closeStream()
      this.currentSessionId = sessionId
      sessionStorage.setItem(CURRENT_SESSION_KEY, sessionId)
      this.items = []
      this.runStatus = 'IDLE'
      this.currentRunId = ''
      this.lastSeq = 0
      this.error = ''
      this.errorCode = 0
      this.approval = null
      this.todos = []
      this.bgTasks = []
      this.loadingHistory = true
      try {
        // 清单与后台任务单独取：它们不属于"消息历史"，刷新页面后也要能恢复
        const [page, todos] = await Promise.all([
          listMessages(sessionId),
          listTodos(sessionId).catch(() => [] as TodoItem[]),
        ])
        this.items = itemsFromMessages(page.items)
        this.todos = todos
        void this.refreshBgTasks()
        const lastRunId = [...page.items].reverse().find((m) => m.runId)?.runId ?? ''
        if (!lastRunId) {
          return
        }
        // 刷新页面后仍要能看到待审批并继续：从/approvals 里找回这个会话挂着的单子
        const pending = (await listPendingApprovals()).find((row) => row.runId === lastRunId)
        const snapshot = await getRun(lastRunId).catch(() => null)
        if (pending) {
          this.approval = pending
          this.runStatus = 'WAITING_APPROVAL'
          this.currentRunId = lastRunId
          this.subscribe(lastRunId, snapshot?.lastSeq ?? 0)
        } else if (snapshot && (snapshot.status === 'RUNNING' || snapshot.status === 'WAITING_APPROVAL')) {
          // 页面刷新时 run 还在跑：接着看流
          this.runStatus = snapshot.status === 'RUNNING' ? 'RUNNING' : 'WAITING_APPROVAL'
          this.currentRunId = lastRunId
          this.subscribe(lastRunId, snapshot.lastSeq)
        }
      } finally {
        this.loadingHistory = false
      }
    },

    async removeSession(sessionId: string) {
      await deleteSession(sessionId)
      this.sessions = this.sessions.filter((s) => s.id !== sessionId)
      if (this.currentSessionId === sessionId) {
        this.currentSessionId = ''
        sessionStorage.removeItem(CURRENT_SESSION_KEY)
        this.items = []
        if (this.sessions.length > 0) {
          await this.openSession(this.sessions[0].id)
        }
      }
    },

    // ---------------------------------------------------------------- 发送
    async send(text: string) {
      const content = text.trim()
      if (!content || this.busy) {
        return false
      }
      if (!this.currentSessionId) {
        await this.newSession()
      }
      this.sending = true
      this.error = ''
      this.errorCode = 0
      try {
        const result = await sendMessage(this.currentSessionId, content)
        this.items = [
          ...this.items,
          { kind: 'message', key: `local-${result.userMessageId}`, role: 'user', content, streaming: false },
        ]
        this.currentRunId = result.runId
        this.lastSeq = 0
        this.runStatus = 'RUNNING'
        this.subscribe(result.runId, 0)
        return true
      } catch (error) {
        this.error = error instanceof Error ? error.message : String(error)
        this.errorCode = error instanceof ApiError ? error.code : 0
        this.runStatus = 'FAILED'
        // 连 run 都没建起来时，往对话里补一行，别让界面看起来"什么都没发生"
        if (this.errorCode !== 50003) {
          this.items = [...this.items, localNotice(`发送失败：${this.error}`)]
        }
        return false
      } finally {
        this.sending = false
      }
    },

    async cancel() {
      if (!this.currentRunId) {
        return
      }
      await cancelRun(this.currentRunId).catch(() => undefined)
    },

    // ---------------------------------------------------------------- 流
    subscribe(runId: string, lastEventId: number) {
      this.closeStream()
      this.streamController = openRunStream(runId, lastEventId, {
        onEvent: (event) => {
          const effect = applyRunEvent(this.items, event)
          this.items = effect.items
          if (effect.todos) {
            this.todos = effect.todos
          }
          if (effect.bgStarted) {
            void this.refreshBgTasks()
          }
          if (effect.approval) {
            this.approval = effect.approval
            this.runStatus = 'WAITING_APPROVAL'
          }
          if (effect.runStatus) {
            this.runStatus = effect.runStatus as RunStatus
          }
          if (effect.error) {
            this.error = effect.error
          }
          if (event.id) {
            const seq = Number(event.id)
            if (!Number.isNaN(seq)) {
              this.lastSeq = Math.max(this.lastSeq, seq)
            }
          }
        },
        onClose: () => {
          if (this.runStatus === 'RUNNING') {
            // 服务端没发 run.completed 就断了：不谎报成功
            this.runStatus = 'FAILED'
            this.error = this.error || '连接已断开，可刷新页面恢复现场'
            this.noticeOnce(`n-close-${runId}`, `连接中断：${this.error}`)
          }
          void this.refreshSessionsQuietly()
        },
        onError: (error) => {
          if (this.runStatus !== 'COMPLETED') {
            this.runStatus = 'FAILED'
            this.error = error instanceof Error ? error.message : String(error)
            this.noticeOnce(`n-err-${runId}`, `事件流异常：${this.error}`)
          }
        },
      })
    },

    /** 同一个 run 的同一条提示只记一次。 */
    noticeOnce(key: string, text: string) {
      if (this.items.some((item) => item.key === key)) {
        return
      }
      this.items = [...this.items, { kind: 'notice', key, text, level: 'error' }]
    },

    closeStream() {
      this.streamController?.abort()
      this.streamController = null
    },

    // ---------------------------------------------------------------- 审批
    async decide(decision: 'APPROVE' | 'DENY', comment?: string) {
      const approval = this.approval
      if (!approval) {
        return
      }
      try {
        await decideApproval(approval.approvalId, decision, comment)
        // 决策成功后流会在同一条 SSE 上继续吐 token（服务端不关通道）
        this.runStatus = 'RUNNING'
      } catch (error) {
        this.error = error instanceof Error ? error.message : String(error)
      } finally {
        this.approval = null
      }
    },

    dismissExpiredApproval() {
      this.approval = null
      this.runStatus = 'RUNNING'
    },

    async refreshSessionsQuietly() {
      try {
        this.sessions = await listSessions()
      } catch {
        // 列表刷新失败不影响聊天
      }
    },

    // ---------------------------------------------------------------- 任务面板
    async refreshBgTasks() {
      try {
        // 不按 runId 过滤：上一个 run 起的后台命令，这个 run 里仍要能看到
        this.bgTasks = await listBgTasks(undefined, 50)
      } catch {
        // 后台任务列表是辅助信息，失败不影响主流程
      }
    },

    async refreshTodos() {
      if (!this.currentSessionId) {
        return
      }
      try {
        this.todos = await listTodos(this.currentSessionId)
      } catch {
        // 同上
      }
    },
  },
})
