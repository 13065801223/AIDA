<script setup lang="ts">
import type { SessionView } from '@/run/api'

defineProps<{
  sessions: SessionView[]
  currentId: string
  busy: boolean
}>()

const emit = defineEmits<{
  (e: 'select', id: string): void
  (e: 'create'): void
  (e: 'remove', id: string): void
}>()

function formatTime(raw: string | null): string {
  if (!raw) {
    return ''
  }
  const date = new Date(raw.endsWith('Z') ? raw : `${raw}Z`)
  const now = Date.now()
  const diff = Math.floor((now - date.getTime()) / 1000)
  if (diff < 60) return '刚刚'
  if (diff < 3600) return `${Math.floor(diff / 60)} 分钟前`
  if (diff < 86400) return `${Math.floor(diff / 3600)} 小时前`
  return `${date.getMonth() + 1}/${date.getDate()}`
}
</script>

<template>
  <aside class="sidebar">
    <el-button type="primary" class="sidebar__new" :disabled="busy" @click="emit('create')">
      + 新建会话
    </el-button>

    <div class="sidebar__list">
      <div
        v-for="session in sessions"
        :key="session.id"
        class="sidebar__item"
        :class="{ 'sidebar__item--active': session.id === currentId }"
        @click="emit('select', session.id)"
      >
        <div class="sidebar__title">{{ session.title || '未命名会话' }}</div>
        <div class="sidebar__meta">
          <span>{{ formatTime(session.lastMessageAt || session.createdAt) }}</span>
          <el-button
            text
            size="small"
            class="sidebar__delete"
            :disabled="busy"
            @click.stop="emit('remove', session.id)"
          >
            删除
          </el-button>
        </div>
      </div>

      <div v-if="sessions.length === 0" class="sidebar__empty">还没有会话，点上方新建</div>
    </div>
  </aside>
</template>

<style scoped>
.sidebar {
  width: 240px;
  flex: 0 0 240px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 16px 12px;
  border-right: 1px solid #e5e7eb;
  background: #fff;
  min-height: 0;
}

.sidebar__new {
  width: 100%;
}

.sidebar__list {
  flex: 1;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.sidebar__item {
  padding: 8px 10px;
  border-radius: 8px;
  cursor: pointer;
  border: 1px solid transparent;
}

.sidebar__item:hover {
  background: #f8fafc;
}

.sidebar__item--active {
  background: #eef2ff;
  border-color: #c7d2fe;
}

.sidebar__title {
  font-size: 13px;
  color: #1f2937;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.sidebar__meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11px;
  color: #9ca3af;
  margin-top: 2px;
}

.sidebar__delete {
  padding: 0;
  height: auto;
  font-size: 11px;
}

.sidebar__empty {
  padding: 24px 8px;
  text-align: center;
  font-size: 12px;
  color: #9ca3af;
}
</style>
