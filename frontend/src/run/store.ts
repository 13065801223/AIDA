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
import { listCitations, type Citation } from '@/knowledge/api'
import type { ChatAttachment } from '@/chat/attachments'

type RunStatus = 'IDLE' | 'RUNNING' | 'WAITING_APPROVAL' | 'COMPLETED' | 'FAILED' | 'CANCELLED'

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
    // M3：每条回答的引用（出处），key = runId。刷新页面后按会话重新拉取
    citations: {} as Record<string, Citation[]>,
    // SSE 句柄不放响应式数据（AbortController 不可序列化），但 pinia 的 state 是最省事的位置
    streamController: null as AbortController | null,
    // 主动关闭（切会话/发新消息）还是被动断开：只有后者才需要重连
    streamClosedByUs: false,
    reconnectTimer: null as number | null,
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
      this.citations = {}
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
      this.citations = {}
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
        void this.loadCitations(sessionId)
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
    /**
     * 发一条消息。
     *
     * `attachments` 是**已上传完成**的附件（fileId 必须有）。上传与发送分开，
     * 是因为"传一半断了"和"消息发不出去"是两种失败，提示与重试都不同。
     */
    async send(text: string, attachments: ChatAttachment[] = [], skills: string[] = []) {
      const content = text.trim()
      const ready = attachments.filter((item) => item.status === 'ready' && item.fileId)
      if ((!content && ready.length === 0) || this.busy) {
        return false
      }
      if (!this.currentSessionId) {
        await this.newSession()
      }
      this.sending = true
      this.error = ''
      this.errorCode = 0
      try {
        const result = await sendMessage(this.currentSessionId, content, ready.map((item) => ({
          fileId: item.fileId as string,
          kind: item.kind,
          caption: item.caption || undefined,
        })), skills)
        this.items = [
          ...this.items,
          {
            kind: 'message',
            key: `local-${result.userMessageId}`,
            role: 'user',
            content,
            streaming: false,
            attachments: ready.length
              ? ready.map((item, index) => ({
                id: item.key,
                kind: item.kind,
                name: item.name,
                mime: item.mime || null,
                sizeBytes: item.sizeBytes,
                width: null,
                height: null,
                pageCount: null,
                caption: item.caption || null,
                sortNo: index,
                previewUrl: item.previewUrl,
              }))
              : undefined,
          },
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
    /**
     * 订阅事件流。
     *
     * `attempt` 是重连次数：断线后先按真实状态对账、补拉已落库的消息，再决定要不要重连。
     * 长 run（实测 171s）期间任何一次网络抖动都不该让用户只看到"卡在工具调用"。
     */
    subscribe(runId: string, lastEventId: number, attempt = 0) {
      this.closeStream()
      this.streamClosedByUs = false
      // onClose 与 onError 可能先后都触发（库内部还会 catch 一次），只处理第一次
      let lost = false
      const onLost = (error: unknown) => {
        if (lost) {
          return
        }
        lost = true
        void this.handleStreamLost(runId, error, attempt)
      }
      this.streamController = openRunStream(runId, lastEventId, {
        onEvent: (event) => {
          const effect = applyRunEvent(this.items, event, runId)
          this.items = effect.items
          if (effect.todos) {
            this.todos = effect.todos
          }
          if (effect.bgStarted) {
            void this.refreshBgTasks()
          }
          if (effect.citations) {
            this.citations = { ...this.citations, [effect.citations.runId]: effect.citations.items }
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
        onClose: () => onLost(null),
        onError: (error) => onLost(error),
      })
    },

    /**
     * 事件流断了之后做什么（M3 修复"总结不显示"）。
     *
     * 顺序很关键：**先查 run 的真实终态，再补拉消息，最后才考虑重连**。
     * 旧实现一断线就把状态改成 FAILED，于是 run 其实跑完了、总结也已落库，
     * 用户却只看到工具卡片，必须手动刷新才行。
     */
    async handleStreamLost(runId: string, error: unknown, attempt: number) {
      // 主动关闭（切会话、发新消息、组件卸载）不处理
      if (this.streamClosedByUs || this.currentRunId !== runId) {
        return
      }
      if (this.runStatus === 'COMPLETED' || this.runStatus === 'FAILED' || this.runStatus === 'CANCELLED') {
        void this.refreshSessionsQuietly()
        void this.loadCitations()
        return
      }

      const snapshot = await getRun(runId).catch(() => null)
      if (this.currentRunId !== runId) {
        return
      }

      const status = snapshot?.status ?? ''
      if (status === 'COMPLETED' || status === 'FAILED' || status === 'CANCELLED') {
        await this.catchUpMessages()
        if (status === 'COMPLETED') {
          this.runStatus = 'COMPLETED'
          this.error = ''
        } else if (status === 'CANCELLED') {
          this.runStatus = 'CANCELLED'
          this.noticeOnce(`n-cancel-${runId}`, '本次执行已取消', 'info')
        } else {
          this.runStatus = 'FAILED'
          this.error = this.error || '执行失败，详情见上方工具卡片'
        }
        void this.refreshSessionsQuietly()
        void this.loadCitations()
        return
      }

      // run 还在跑：先补上断线期间已落库的文本，再重连续传
      await this.catchUpMessages()
      const maxAttempts = 6
      if (attempt >= maxAttempts) {
        this.runStatus = 'FAILED'
        this.error = error instanceof Error ? error.message : '事件流中断'
        this.noticeOnce(`n-lost-${runId}`,
          '事件流多次重连失败：已补拉已产出的内容，稍后刷新可看到完整结果')
        return
      }
      const delay = Math.min(8000, 600 * 2 ** attempt)
      this.noticeOnce(`n-retry-${runId}`,
        `事件流中断，${Math.round(delay / 1000)} 秒后重连（第 ${attempt + 1} 次）`, 'info')
      this.reconnectTimer = window.setTimeout(() => {
        this.reconnectTimer = null
        if (this.currentRunId === runId && !this.streamClosedByUs) {
          this.subscribe(runId, this.lastSeq, attempt + 1)
        }
      }, delay)
    },

    /**
     * 用数据库里的消息对齐时间线。
     *
     * 事件流丢了多少都不要紧：消息在 run 过程中就已落库，这里按 key（m-{messageId}）
     * 合并——同 key 用更完整的内容覆盖（流式可能只渲染了一半），缺的补上。
     */
    async catchUpMessages() {
      const sessionId = this.currentSessionId
      if (!sessionId) {
        return
      }
      try {
        // 分页拉到末尾：afterSeq=0 只取最早的 200 条，长会话里最新那条总结会被漏掉
        let after = 0
        for (let page = 0; page < 5; page += 1) {
          const result = await listMessages(sessionId, after, 200)
          const fromDb = itemsFromMessages(result.items)
          const merged = [...this.items]
          for (const incoming of fromDb) {
            const index = merged.findIndex((item) => item.key === incoming.key)
            if (index < 0) {
              merged.push(incoming)
              continue
            }
            const existing = merged[index]
            if (
              existing.kind === 'message' &&
              incoming.kind === 'message' &&
              incoming.content.length >= existing.content.length
            ) {
              merged[index] = { ...existing, content: incoming.content, streaming: false }
            }
          }
          this.items = merged
          if (!result.hasMore || result.items.length === 0) {
            break
          }
          after = result.lastSeq
        }
      } catch {
        // 补拉失败不影响重连：下一次会再试
      }
    },

    /** 同一个 run 的同一条提示只记一次。 */
    noticeOnce(key: string, text: string, level: 'error' | 'info' = 'error') {
      if (this.items.some((item) => item.key === key)) {
        return
      }
      this.items = [...this.items, { kind: 'notice', key, text, level }]
    },

    closeStream() {
      this.streamClosedByUs = true
      if (this.reconnectTimer !== null) {
        window.clearTimeout(this.reconnectTimer)
        this.reconnectTimer = null
      }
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

    async loadCitations(sessionId?: string) {
      const target = sessionId ?? this.currentSessionId
      if (!target) {
        return
      }
      try {
        const rows = await listCitations(target)
        const grouped: Record<string, Citation[]> = {}
        for (const row of rows) {
          grouped[row.runId] = grouped[row.runId] ? [...grouped[row.runId], row] : [row]
        }
        this.citations = { ...this.citations, ...grouped }
      } catch {
        // 引用是辅助信息，拉不到不影响聊天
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
