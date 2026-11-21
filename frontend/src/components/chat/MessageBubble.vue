<script setup lang="ts">
import type { DisplayAttachment } from '@/run/service'

defineProps<{
  role: 'user' | 'assistant'
  content: string
  streaming?: boolean
  attachments?: DisplayAttachment[]
}>()

const KIND_LABEL: Record<string, string> = {
  image: '图片',
  pdf: 'PDF',
  docx: 'Word',
  xlsx: 'Excel',
}

function labelOf(kind: string): string {
  return KIND_LABEL[kind] ?? '文件'
}

function sizeOf(bytes: number): string {
  if (!bytes) {
    return ''
  }
  return bytes < 1024 * 1024 ? `${Math.round(bytes / 1024)} KB` : `${(bytes / 1024 / 1024).toFixed(1)} MB`
}
</script>

<template>
  <div class="bubble" :class="`bubble--${role}`">
    <div class="bubble__avatar">{{ role === 'user' ? '我' : 'AI' }}</div>
    <div class="bubble__body">
      <!-- 附件放在文字上方：先看到"发了什么"，再读"说了什么" -->
      <div v-if="attachments && attachments.length" class="bubble__attachments">
        <template v-for="item in attachments" :key="item.id">
          <el-image
            v-if="item.kind === 'image' && item.previewUrl"
            :src="item.previewUrl"
            :preview-src-list="[item.previewUrl]"
            :initial-index="0"
            fit="cover"
            preview-teleported
            class="bubble__thumb"
          />
          <div v-else class="bubble__file">
            <span class="bubble__file-kind">{{ labelOf(item.kind) }}</span>
            <span class="bubble__file-name" :title="item.name">{{ item.name }}</span>
            <span class="bubble__file-size">{{ sizeOf(item.sizeBytes) }}</span>
          </div>
        </template>
      </div>
      <div v-if="content || streaming" class="bubble__text">
        <slot>{{ content }}</slot>
        <span v-if="streaming" class="bubble__cursor" />
      </div>
    </div>
  </div>
</template>

<style scoped>
.bubble {
  display: flex;
  gap: 10px;
  align-items: flex-start;
}

.bubble--user {
  flex-direction: row-reverse;
}

.bubble__avatar {
  flex: 0 0 28px;
  width: 28px;
  height: 28px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  font-weight: 600;
  color: #fff;
  background: #94a3b8;
}

.bubble--assistant .bubble__avatar {
  background: #4f46e5;
}

.bubble__body {
  max-width: min(680px, 78%);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.bubble--user .bubble__body {
  align-items: flex-end;
}

.bubble__attachments {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.bubble__thumb {
  width: 96px;
  height: 96px;
  border-radius: 10px;
  border: 1px solid #c7d2fe;
  cursor: zoom-in;
}

.bubble__file {
  display: flex;
  align-items: center;
  gap: 6px;
  max-width: 260px;
  padding: 6px 10px;
  border-radius: 10px;
  background: #fff;
  border: 1px solid #e5e7eb;
  font-size: 12px;
  color: #374151;
}

.bubble__file-kind {
  flex: 0 0 auto;
  padding: 1px 6px;
  border-radius: 4px;
  background: #eef2ff;
  color: #4338ca;
  font-weight: 600;
}

.bubble__file-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.bubble__file-size {
  flex: 0 0 auto;
  color: #9ca3af;
}

.bubble__text {
  padding: 10px 14px;
  border-radius: 12px;
  background: #fff;
  border: 1px solid #e5e7eb;
  font-size: 14px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
}

.bubble--user .bubble__text {
  background: #eef2ff;
  border-color: #c7d2fe;
}

.bubble__cursor {
  display: inline-block;
  width: 7px;
  height: 15px;
  margin-left: 2px;
  vertical-align: -2px;
  background: #6366f1;
  animation: blink 1s steps(2, start) infinite;
}

@keyframes blink {
  to {
    visibility: hidden;
  }
}
</style>
