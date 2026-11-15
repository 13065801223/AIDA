<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import type { ApprovalView } from '@/run/api'
import { toolSummary } from '@/run/service'

const props = defineProps<{ approval: ApprovalView }>()
const emit = defineEmits<{
  (e: 'decide', decision: 'APPROVE' | 'DENY', comment?: string): void
  (e: 'expired'): void
}>()

const comment = ref('')
const remainMs = ref(0)
let timer: number | undefined

/** 危险片段高亮：只做展示，判定在 Java（这里不参与任何决策）。 */
const DANGEROUS = /(\brm\b|\bdel\b|\brd\b|\brmdir\b|\bformat\b|\bshutdown\b|\bmove\b|\brename\b|\btaskkill\b|\breg\s+add\b|\breg\s+delete\b)/gi

interface Segment {
  text: string
  danger: boolean
}

const segments = computed<Segment[]>(() => {
  const summary = toolSummary(props.approval.toolName, props.approval.input)
  const raw = summary || JSON.stringify(props.approval.input, null, 2)
  const parts: Segment[] = []
  let lastIndex = 0
  for (const match of raw.matchAll(DANGEROUS)) {
    const index = match.index ?? 0
    if (index > lastIndex) {
      parts.push({ text: raw.slice(lastIndex, index), danger: false })
    }
    parts.push({ text: match[0], danger: true })
    lastIndex = index + match[0].length
  }
  if (lastIndex < raw.length) {
    parts.push({ text: raw.slice(lastIndex), danger: false })
  }
  return parts.length > 0 ? parts : [{ text: raw, danger: false }]
})

const inputLines = computed(() =>
  Object.entries(props.approval.input ?? {}).map(([key, value]) => ({
    key,
    value: typeof value === 'string' ? value : JSON.stringify(value),
  })),
)

const seconds = computed(() => Math.max(0, Math.ceil(remainMs.value / 1000)))
const progress = computed(() => {
  const total = Math.max(1, props.approval.expiresAt - (startedAt ?? Date.now()))
  return Math.min(100, Math.max(0, (remainMs.value / total) * 100))
})
let startedAt = 0

function tick() {
  remainMs.value = props.approval.expiresAt - Date.now()
  if (remainMs.value <= 0) {
    stop()
    emit('expired')
  }
}

function stop() {
  if (timer) {
    window.clearInterval(timer)
    timer = undefined
  }
}

watch(
  () => props.approval.approvalId,
  () => {
    stop()
    comment.value = ''
    startedAt = Date.now()
    tick()
    timer = window.setInterval(tick, 200)
  },
  { immediate: true },
)

onBeforeUnmount(stop)
</script>

<template>
  <div class="approval-mask">
    <div class="approval">
      <header class="approval__head">
        <div class="approval__title">
          <el-tag type="warning" effect="dark" size="small">需要确认</el-tag>
          <strong>{{ approval.toolName }}</strong>
        </div>
        <div class="approval__countdown" :class="{ 'approval__countdown--danger': seconds <= 15 }">
          {{ seconds }}s
        </div>
      </header>

      <el-progress
        :percentage="progress"
        :show-text="false"
        :stroke-width="4"
        :status="seconds <= 15 ? 'exception' : 'warning'"
        class="approval__progress"
      />

      <p class="approval__reason">{{ approval.reason || '该操作会修改本机状态' }}</p>

      <div class="approval__command">
        <span v-for="(segment, index) in segments" :key="index" :class="{ 'is-danger': segment.danger }">
          {{ segment.text }}
        </span>
      </div>

      <el-descriptions v-if="inputLines.length > 1" :column="1" size="small" border class="approval__input">
        <el-descriptions-item v-for="line in inputLines" :key="line.key" :label="line.key">
          <code>{{ line.value }}</code>
        </el-descriptions-item>
      </el-descriptions>

      <el-input
        v-model="comment"
        size="small"
        maxlength="200"
        placeholder="备注（可选，会记入审批日志并回给模型）"
      />

      <footer class="approval__actions">
        <el-button
          size="small"
          @click="emit('decide', 'DENY', comment || '用户拒绝，未说明原因')"
        >
          拒绝并说明
        </el-button>
        <el-button type="danger" size="small" @click="emit('decide', 'APPROVE', comment)">
          确认执行
        </el-button>
      </footer>

      <p class="approval__hint">
        审批单不可复用；超时或刷新页面后失效。执行前请确认命令与路径。
      </p>
    </div>
  </div>
</template>

<style scoped>
.approval-mask {
  position: fixed;
  inset: 0;
  z-index: 2000;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(15, 23, 42, 0.45);
  backdrop-filter: blur(2px);
}

.approval {
  width: min(560px, calc(100vw - 32px));
  padding: 20px;
  border-radius: 14px;
  background: #fff;
  box-shadow: 0 24px 60px rgba(15, 23, 42, 0.25);
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.approval__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.approval__title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 15px;
}

.approval__countdown {
  font-variant-numeric: tabular-nums;
  font-weight: 600;
  color: #b45309;
}

.approval__countdown--danger {
  color: #dc2626;
}

.approval__progress {
  margin-top: -6px;
}

.approval__reason {
  margin: 0;
  font-size: 13px;
  color: #6b7280;
}

.approval__command {
  padding: 12px 14px;
  border-radius: 10px;
  background: #0f172a;
  color: #e2e8f0;
  font-family: 'Cascadia Mono', Consolas, monospace;
  font-size: 13px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
}

.approval__command .is-danger {
  color: #fca5a5;
  font-weight: 700;
  text-decoration: underline;
  text-underline-offset: 2px;
}

.approval__input code {
  font-family: 'Cascadia Mono', Consolas, monospace;
  font-size: 12px;
  word-break: break-all;
}

.approval__actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.approval__hint {
  margin: 0;
  font-size: 12px;
  color: #9ca3af;
}
</style>
