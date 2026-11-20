<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getBgOutput, type BgTaskView, type TodoItem } from '@/task/api'
import { toolSummary, type ChatItem } from '@/run/service'

/**
 * 右侧任务面板：清单 / 后台任务 / 运行时间线。
 *
 * <p>三块共用一个面板是刻意的：它们回答的是同一个问题"它现在做到哪了"。
 * 分成三个抽屉会让用户在排查时来回切换，反而看不到因果。</p>
 */
const props = defineProps<{
  todos: TodoItem[]
  bgTasks: BgTaskView[]
  timeline: Extract<ChatItem, { kind: 'tool' }>[]
  tab: 'todos' | 'bg' | 'timeline'
  running: boolean
}>()

const emit = defineEmits<{
  (e: 'update:tab', value: 'todos' | 'bg' | 'timeline'): void
  (e: 'refresh'): void
  (e: 'close'): void
}>()

const outputVisible = ref(false)
const outputTitle = ref('')
const outputText = ref('')
const outputLoading = ref(false)

const progress = computed(() => ({
  done: props.todos.filter((item) => item.status === 'DONE').length,
  total: props.todos.length,
}))

const STATUS_TEXT: Record<string, string> = {
  PENDING: '待办',
  IN_PROGRESS: '进行中',
  DONE: '完成',
  CANCELLED: '已取消',
}

const BG_TYPE: Record<string, 'success' | 'primary' | 'warning' | 'danger' | 'info'> = {
  RUNNING: 'primary',
  COMPLETED: 'success',
  FAILED: 'danger',
  KILLED: 'warning',
  INTERRUPTED: 'warning',
}

function todoType(status: string) {
  if (status === 'DONE') {
    return 'success'
  }
  if (status === 'IN_PROGRESS') {
    return 'primary'
  }
  if (status === 'CANCELLED') {
    return 'info'
  }
  return 'info'
}

function duration(task: BgTaskView): string {
  const start = new Date(task.startedAt).getTime()
  const end = task.endedAt ? new Date(task.endedAt).getTime() : Date.now()
  if (Number.isNaN(start)) {
    return ''
  }
  const seconds = Math.max(0, Math.round((end - start) / 1000))
  return seconds >= 60 ? `${Math.floor(seconds / 60)}m${seconds % 60}s` : `${seconds}s`
}

async function openOutput(task: BgTaskView) {
  outputTitle.value = task.command
  outputText.value = ''
  outputVisible.value = true
  outputLoading.value = true
  try {
    const result = await getBgOutput(task.id, 20000, 0)
    outputText.value = result.text || '(暂无输出)'
    if (result.source === 'db') {
      outputText.value += '\n\n[来自数据库的最后已知输出：agent 已重启，完整日志不在了]'
    }
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
    outputVisible.value = false
  } finally {
    outputLoading.value = false
  }
}

function refresh() {
  emit('refresh')
}

/** 只看最后两行：进度要看"现在在干嘛"，不是整份日志。 */
function lastLines(task: BgTaskView): string {
  const text = (task.preview ?? '').trim()
  if (!text) {
    return ''
  }
  const lines = text.split(/\r?\n/).filter((line) => line.trim())
  return lines.slice(-2).join('\n')
}

let pollTimer: number | undefined
onMounted(() => {
  // 后台任务的状态只在 agent 里：面板打开时每 4 秒拉一次，才有"进度可看"
  pollTimer = window.setInterval(() => emit('refresh'), 4000)
})
onBeforeUnmount(() => {
  if (pollTimer) {
    window.clearInterval(pollTimer)
  }
})
</script>

<template>
  <aside class="panel">
    <header class="panel__head">
      <div class="panel__title">
        任务
        <span v-if="progress.total" class="panel__progress">{{ progress.done }}/{{ progress.total }}</span>
        <span v-if="running" class="panel__live">运行中</span>
      </div>
      <div class="panel__actions">
        <el-button text size="small" @click="refresh">刷新</el-button>
        <el-button text size="small" @click="emit('close')">收起</el-button>
      </div>
    </header>

    <el-tabs
      :model-value="tab"
      class="panel__tabs"
      @update:model-value="(value: string | number) => emit('update:tab', value as 'todos' | 'bg' | 'timeline')"
    >
      <el-tab-pane label="清单" name="todos">
        <div v-if="todos.length === 0" class="panel__empty">还没有清单。多步骤任务开始时模型会自己列。</div>
        <ul v-else class="todo">
          <li v-for="item in todos" :key="item.id" class="todo__item">
            <el-tag size="small" :type="todoType(item.status)" effect="light" round>
              {{ STATUS_TEXT[item.status] || item.status }}
            </el-tag>
            <div class="todo__body">
              <div class="todo__title" :class="{ 'todo__title--done': item.status === 'DONE' }">
                {{ item.title }}
              </div>
              <div v-if="item.note" class="todo__note">{{ item.note }}</div>
            </div>
          </li>
        </ul>
      </el-tab-pane>

      <el-tab-pane name="bg">
        <template #label>
          后台<span v-if="bgTasks.length" class="panel__badge">{{ bgTasks.length }}</span>
        </template>
        <div v-if="bgTasks.length === 0" class="panel__empty">没有后台命令。长命令会自动转后台。</div>
        <ul v-else class="bg">
          <li v-for="task in bgTasks" :key="task.id" class="bg__item">
            <div class="bg__head">
              <el-tag size="small" :type="BG_TYPE[task.status] || 'info'" effect="light" round>
                {{ task.status }}
              </el-tag>
              <span class="bg__time">{{ duration(task) }}</span>
              <span v-if="task.exitCode !== null" class="bg__time">exit {{ task.exitCode }}</span>
            </div>
            <div class="bg__cmd">{{ task.command }}</div>
            <pre v-if="lastLines(task)" class="bg__tail">{{ lastLines(task) }}</pre>
            <el-button text size="small" @click="openOutput(task)">查看输出</el-button>
          </li>
        </ul>
      </el-tab-pane>

      <el-tab-pane label="时间线" name="timeline">
        <div v-if="timeline.length === 0" class="panel__empty">本轮还没有工具调用。</div>
        <ol v-else class="timeline">
          <li v-for="item in timeline" :key="item.key" class="timeline__row">
            <span class="timeline__dot" :class="`timeline__dot--${item.status}`" />
            <div class="timeline__body">
              <div class="timeline__name">{{ item.name }}</div>
              <div class="timeline__summary">{{ toolSummary(item.name, item.input) || '（无参数）' }}</div>
            </div>
            <span class="timeline__ms">{{ item.durationMs ?? 0 }}ms</span>
          </li>
        </ol>
      </el-tab-pane>
    </el-tabs>

    <el-dialog v-model="outputVisible" :title="outputTitle" width="70%" append-to-body>
      <pre v-loading="outputLoading" class="panel__output">{{ outputText }}</pre>
    </el-dialog>
  </aside>
</template>

<style scoped>
.panel {
  flex: 0 0 300px;
  display: flex;
  flex-direction: column;
  min-height: 0;
  border-left: 1px solid #e5e7eb;
  background: #fff;
}

.panel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 14px;
  border-bottom: 1px solid #f1f5f9;
}

.panel__title {
  font-size: 13px;
  font-weight: 600;
  color: #1f2937;
  display: flex;
  align-items: center;
  gap: 8px;
}

.panel__progress {
  font-weight: 500;
  color: #4338ca;
}

.panel__live {
  font-size: 11px;
  font-weight: 500;
  color: #0f766e;
  background: #ccfbf1;
  border-radius: 999px;
  padding: 1px 8px;
}

.panel__actions {
  display: flex;
  gap: 2px;
}

.panel__tabs {
  flex: 1;
  min-height: 0;
  padding: 0 12px;
  overflow-y: auto;
}

.panel__empty {
  color: #9ca3af;
  font-size: 12px;
  line-height: 1.8;
  padding: 12px 2px;
}

.panel__badge {
  margin-left: 4px;
  background: #e0e7ff;
  color: #4338ca;
  border-radius: 999px;
  padding: 0 6px;
  font-size: 11px;
}

.todo {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.todo__item {
  display: flex;
  gap: 8px;
  align-items: flex-start;
}

.todo__body {
  min-width: 0;
}

.todo__title {
  font-size: 13px;
  color: #1f2937;
  line-height: 1.5;
  word-break: break-word;
}

.todo__title--done {
  color: #9ca3af;
  text-decoration: line-through;
}

.todo__note {
  font-size: 12px;
  color: #6b7280;
  margin-top: 2px;
  word-break: break-all;
}

.bg {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.bg__item {
  border: 1px solid #eef2f7;
  border-radius: 8px;
  padding: 8px 10px;
}

.bg__head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.bg__time {
  font-size: 11px;
  color: #9ca3af;
}

.bg__cmd {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  color: #374151;
  margin: 6px 0 2px;
  word-break: break-all;
  max-height: 54px;
  overflow: hidden;
}

.bg__tail {
  margin: 4px 0;
  padding: 6px 8px;
  background: #f8fafc;
  border-radius: 6px;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11px;
  line-height: 1.5;
  color: #475569;
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 44px;
  overflow: hidden;
}

.timeline {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.timeline__row {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}

.timeline__dot {
  flex: 0 0 8px;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  margin-top: 5px;
  background: #cbd5e1;
}

.timeline__dot--ok {
  background: #10b981;
}

.timeline__dot--running {
  background: #6366f1;
}

.timeline__dot--failed,
.timeline__dot--mismatch {
  background: #ef4444;
}

.timeline__dot--denied {
  background: #f59e0b;
}

.timeline__body {
  flex: 1;
  min-width: 0;
}

.timeline__name {
  font-size: 12px;
  font-weight: 600;
  color: #374151;
}

.timeline__summary {
  font-size: 12px;
  color: #6b7280;
  word-break: break-all;
}

.timeline__ms {
  font-size: 11px;
  color: #9ca3af;
}

.panel__output {
  max-height: 60vh;
  overflow: auto;
  background: #0f172a;
  color: #e2e8f0;
  padding: 12px;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
  margin: 0;
}
</style>
