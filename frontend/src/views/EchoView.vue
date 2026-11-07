<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { openEchoStream, startEcho } from '@/api/echo'

type StreamStatus = 'idle' | 'connecting' | 'streaming' | 'completed' | 'failed'

const input = ref('你好，AIDA')
const output = ref('')
const status = ref<StreamStatus>('idle')
const runId = ref('')
const errorMessage = ref('')
const elapsedMs = ref(0)

let controller: AbortController | null = null
let startedAt = 0

const STATUS_TEXT: Record<StreamStatus, string> = {
  idle: '待发送',
  connecting: '连接中',
  streaming: '流式',
  completed: '完成',
  failed: '失败',
}

const STATUS_TYPE: Record<StreamStatus, 'info' | 'warning' | 'primary' | 'success' | 'danger'> = {
  idle: 'info',
  connecting: 'warning',
  streaming: 'primary',
  completed: 'success',
  failed: 'danger',
}

const statusText = computed(() => STATUS_TEXT[status.value])
const statusType = computed(() => STATUS_TYPE[status.value])
const busy = computed(() => status.value === 'connecting' || status.value === 'streaming')

function reset() {
  controller?.abort()
  controller = null
  output.value = ''
  errorMessage.value = ''
  runId.value = ''
  elapsedMs.value = 0
}

async function send() {
  const text = input.value.trim()
  if (!text) {
    ElMessage.warning('请先输入内容')
    return
  }

  reset()
  status.value = 'connecting'
  startedAt = performance.now()

  try {
    const started = await startEcho(text)
    runId.value = started.runId
  } catch (error) {
    status.value = 'failed'
    errorMessage.value = error instanceof Error ? error.message : String(error)
    return
  }

  controller = openEchoStream(runId.value, {
    onEvent(event) {
      switch (event.event) {
        case 'message.start':
          status.value = 'streaming'
          break
        case 'message.delta':
          status.value = 'streaming'
          output.value += String(event.data.delta ?? '')
          break
        case 'message.end':
          break
        case 'run.completed':
          status.value = 'completed'
          elapsedMs.value = Math.round(performance.now() - startedAt)
          break
        case 'run.failed':
          status.value = 'failed'
          errorMessage.value = String(event.data.message ?? '运行失败')
          break
        default:
          // heartbeat / run.started 等不需要渲染
          break
      }
    },
    onClose() {
      if (status.value === 'streaming' || status.value === 'connecting') {
        status.value = 'completed'
        elapsedMs.value = Math.round(performance.now() - startedAt)
      }
    },
    onError(error) {
      if (status.value === 'failed') {
        return
      }
      status.value = 'failed'
      errorMessage.value = error instanceof Error ? error.message : String(error)
    },
  })
}

onBeforeUnmount(() => {
  controller?.abort()
})
</script>

<template>
  <el-card shadow="never">
    <el-form label-position="top" @submit.prevent>
      <el-form-item label="发送内容（M0 只回显固定文本 pong，不调用模型）">
        <el-input
          v-model="input"
          type="textarea"
          :rows="3"
          maxlength="2000"
          show-word-limit
          placeholder="随便输入点什么，回车不会发送，点右侧按钮"
          :disabled="busy"
        />
      </el-form-item>
    </el-form>

    <div class="aida-actions">
      <el-button type="primary" :loading="status === 'connecting'" :disabled="busy" @click="send">
        发送并订阅 SSE
      </el-button>
      <el-tag :type="statusType" effect="light">{{ statusText }}</el-tag>
      <span v-if="runId" class="aida-run">runId：{{ runId }}</span>
      <span v-if="elapsedMs" class="aida-run">{{ elapsedMs }}ms</span>
    </div>

    <el-alert
      v-if="errorMessage"
      class="aida-alert"
      type="error"
      show-icon
      :closable="false"
      :title="errorMessage"
    />

    <div
      class="aida-output"
      :class="{ 'aida-output--empty': !output, 'aida-cursor': status === 'streaming' && !!output }"
    >
      {{ output || '回显结果会逐字出现在这里…' }}
    </div>
  </el-card>
</template>

<style scoped>
.aida-actions {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 16px;
}

.aida-run {
  font-size: 12px;
  color: #6b7280;
  font-family: 'Cascadia Mono', Consolas, monospace;
}

.aida-alert {
  margin-bottom: 16px;
}
</style>
