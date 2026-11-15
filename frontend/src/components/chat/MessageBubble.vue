<script setup lang="ts">
defineProps<{ role: 'user' | 'assistant'; content: string; streaming?: boolean }>()
</script>

<template>
  <div class="bubble" :class="`bubble--${role}`">
    <div class="bubble__avatar">{{ role === 'user' ? '我' : 'AI' }}</div>
    <div class="bubble__body">
      <div class="bubble__text">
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
