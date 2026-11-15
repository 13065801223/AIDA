<script setup lang="ts">
import { computed, ref } from 'vue'
import type { ChatItem } from '@/run/service'
import { toolSummary } from '@/run/service'

type ToolItem = Extract<ChatItem, { kind: 'tool' }>

const props = defineProps<{ item: ToolItem }>()

const expanded = ref(false)

const STATUS_TEXT: Record<ToolItem['status'], string> = {
  running: '执行中',
  ok: '已完成',
  failed: '失败',
  denied: '已拒绝',
  mismatch: '审批不符',
}

const STATUS_TYPE: Record<ToolItem['status'], 'info' | 'success' | 'warning' | 'danger'> = {
  running: 'info',
  ok: 'success',
  failed: 'danger',
  denied: 'warning',
  mismatch: 'danger',
}

const LEVEL_TEXT: Record<string, string> = {
  ALLOW: '免确认',
  CONFIRM: '需确认',
  DENY: '硬拒绝',
}

const summary = computed(() => toolSummary(props.item.name, props.item.input))
const extraLines = computed(() =>
  Object.entries(props.item.input ?? {})
    .filter(([key]) => key !== 'command' && key !== 'path')
    .map(([key, value]) => ({ key, value: typeof value === 'string' ? value : JSON.stringify(value) })),
)
</script>

<template>
  <div class="tool" :class="`tool--${item.status}`">
    <header class="tool__head" @click="expanded = !expanded">
      <div class="tool__name">
        <span class="tool__icon">{{ expanded ? '▾' : '▸' }}</span>
        <code>{{ item.name }}</code>
        <el-tag size="small" :type="STATUS_TYPE[item.status]" effect="light">
          {{ STATUS_TEXT[item.status] }}
        </el-tag>
        <el-tag size="small" type="info" effect="plain">{{ LEVEL_TEXT[item.level] ?? item.level }}</el-tag>
        <span v-if="item.durationMs" class="tool__meta">{{ item.durationMs }}ms</span>
      </div>
      <div v-if="summary && !expanded" class="tool__summary">{{ summary }}</div>
    </header>

    <div v-if="expanded" class="tool__body">
      <div class="tool__section">
        <div class="tool__label">输入</div>
        <pre class="tool__pre">{{ JSON.stringify(item.input, null, 2) }}</pre>
        <div v-if="extraLines.length === 0" class="tool__hint">（无其它参数）</div>
      </div>
      <div class="tool__section">
        <div class="tool__label">
          输出
          <span v-if="item.truncated" class="tool__badge">已截断</span>
          <span v-if="item.errorCode" class="tool__badge tool__badge--error">{{ item.errorCode }}</span>
        </div>
        <pre class="tool__pre">{{ item.preview || (item.status === 'running' ? '等待结果…' : '（无输出）') }}</pre>
      </div>
      <div v-if="item.reason" class="tool__hint">判定原因：{{ item.reason }}</div>
    </div>
  </div>
</template>

<style scoped>
.tool {
  border: 1px solid #e5e7eb;
  border-radius: 10px;
  background: #fbfcfd;
  overflow: hidden;
}

.tool--denied,
.tool--mismatch {
  border-color: #fca5a5;
  background: #fff7f7;
}

.tool__head {
  padding: 10px 12px;
  cursor: pointer;
  user-select: none;
}

.tool__name {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 13px;
}

.tool__icon {
  color: #9ca3af;
  font-size: 12px;
}

.tool__name code {
  font-family: 'Cascadia Mono', Consolas, monospace;
  font-weight: 600;
  color: #1f2937;
}

.tool__meta {
  font-size: 12px;
  color: #9ca3af;
  font-variant-numeric: tabular-nums;
}

.tool__summary {
  margin-top: 6px;
  font-size: 12px;
  color: #6b7280;
  font-family: 'Cascadia Mono', Consolas, monospace;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.tool__body {
  padding: 0 12px 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.tool__label {
  font-size: 12px;
  color: #6b7280;
  margin-bottom: 4px;
  display: flex;
  align-items: center;
  gap: 6px;
}

.tool__badge {
  padding: 0 6px;
  border-radius: 4px;
  background: #f3f4f6;
  color: #6b7280;
  font-size: 11px;
}

.tool__badge--error {
  background: #fee2e2;
  color: #b91c1c;
}

.tool__pre {
  margin: 0;
  padding: 10px;
  max-height: 260px;
  overflow: auto;
  border-radius: 8px;
  background: #0f172a;
  color: #e2e8f0;
  font-family: 'Cascadia Mono', Consolas, monospace;
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
}

.tool__hint {
  font-size: 12px;
  color: #9ca3af;
}
</style>
