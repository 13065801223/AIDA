<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import MessageBubble from '@/components/chat/MessageBubble.vue'
import ToolCard from '@/components/chat/ToolCard.vue'
import ApprovalDialog from '@/components/chat/ApprovalDialog.vue'
import SessionSidebar from '@/components/chat/SessionSidebar.vue'
import TaskPanel from '@/components/task/TaskPanel.vue'
import CitationList from '@/components/knowledge/CitationList.vue'
import { useRouter } from 'vue-router'
import { useChatStore } from '@/run/store'

const chat = useChatStore()
const router = useRouter()
const input = ref('')
const listRef = ref<HTMLElement | null>(null)

const STATUS_TEXT: Record<string, string> = {
  IDLE: '待发送',
  RUNNING: '执行中',
  WAITING_APPROVAL: '等待审批',
  COMPLETED: '已完成',
  FAILED: '失败',
  CANCELLED: '已取消',
}

const STATUS_TYPE: Record<string, 'info' | 'primary' | 'warning' | 'success' | 'danger'> = {
  IDLE: 'info',
  RUNNING: 'primary',
  WAITING_APPROVAL: 'warning',
  COMPLETED: 'success',
  FAILED: 'danger',
  CANCELLED: 'info',
}

const placeholder = computed(() =>
  chat.busy ? '上一条还在执行…' : '说点什么，比如「打开记事本」或「看看桌面有什么文件」',
)

function scrollToBottom() {
  void nextTick(() => {
    const el = listRef.value
    if (el) {
      el.scrollTop = el.scrollHeight
    }
  })
}

watch(() => chat.items.length, scrollToBottom)
watch(
  () => chat.items.map((item) => (item.kind === 'message' ? item.content.length : 0)).join(','),
  scrollToBottom,
)

async function send() {
  const text = input.value.trim()
  if (!text) {
    return
  }
  input.value = ''
  const ok = await chat.send(text)
  if (!ok && chat.error && chat.errorCode !== 50003) {
    ElMessage.error(chat.error)
  }
}

async function onDecide(decision: 'APPROVE' | 'DENY', comment?: string) {
  await chat.decide(decision, comment)
  scrollToBottom()
}

async function onExpired() {
  ElMessage.warning('审批已超时，已自动拒绝')
  await chat.decide('DENY', '审批超时，自动拒绝')
}

async function removeSession(id: string) {
  try {
    await ElMessageBox.confirm('删除后会话不再出现在列表里（数据保留，可恢复）', '删除会话', {
      confirmButtonText: '删除',
      cancelButtonText: '取消',
      type: 'warning',
    })
  } catch {
    return
  }
  await chat.removeSession(id)
}

onMounted(async () => {
  try {
    await chat.loadSessions()
    // 新窗口/新标签页没有"本标签页会话" → 直接开一个新会话，不去继承别人的旧会话
    if (!chat.currentSessionId) {
      await chat.newSession()
    }
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  }
  scrollToBottom()
})

onBeforeUnmount(() => {
  // 只关流，不取消 run：关闭页面不等于取消任务
  chat.closeStream()
})
</script>

<template>
  <div class="chat">
    <SessionSidebar
      :sessions="chat.sessions"
      :current-id="chat.currentSessionId"
      :busy="chat.busy"
      @select="chat.openSession"
      @create="chat.newSession"
      @remove="removeSession"
    />

    <section class="chat__main">
      <header class="chat__head">
        <div class="chat__title">{{ chat.currentSession?.title || '新会话' }}</div>
        <div class="chat__status">
          <el-tag :type="STATUS_TYPE[chat.runStatus]" effect="light" round size="small">
            {{ STATUS_TEXT[chat.runStatus] }}
          </el-tag>
          <el-button v-if="chat.busy" text size="small" type="danger" @click="chat.cancel">
            取消
          </el-button>
          <el-button text size="small" @click="chat.panelOpen = !chat.panelOpen">
            {{ chat.panelOpen ? '隐藏任务面板' : '任务面板' }}
          </el-button>
        </div>
      </header>

      <div ref="listRef" class="chat__list">
        <div v-if="chat.loadingHistory" class="chat__empty">正在加载历史…</div>
        <div v-else-if="chat.items.length === 0" class="chat__empty">
          <p>这是 M1 的真链路：模型决定调用哪个工具 → 权限引擎判定 → 需要确认时弹审批。</p>
          <p>试试：「打开记事本」或「把桌面上的 a.txt 移到 D 盘」。</p>
        </div>

        <template v-for="item in chat.items" :key="item.key">
          <div v-if="item.kind === 'notice'" class="chat__notice" :class="`chat__notice--${item.level}`">
            {{ item.text }}
          </div>
          <ToolCard v-else-if="item.kind === 'tool'" :item="item" />
          <template v-else>
            <MessageBubble
              :role="item.role"
              :content="item.content"
              :streaming="item.streaming"
            />
            <!-- M3：回答的出处。按 runId 关联，点开看检索当时命中的原文片段 -->
            <CitationList
              v-if="item.role === 'assistant'"
              :citations="chat.citations[item.runId || chat.currentRunId] || []"
            />
          </template>
        </template>
      </div>

      <el-alert
        v-if="chat.error && chat.errorCode === 50003"
        class="chat__error"
        type="warning"
        show-icon
        :closable="false"
        title="还没有可用的模型配置"
      >
        <template #default>
          <div class="chat__error-body">
            <span>先在「模型设置」里填 baseUrl / apiKey / model 三项（只支持 OpenAI 兼容端点）。</span>
            <el-button type="primary" size="small" @click="router.push('/settings')">
              去模型设置
            </el-button>
          </div>
        </template>
      </el-alert>

      <el-alert
        v-else-if="chat.error"
        class="chat__error"
        type="error"
        show-icon
        :closable="true"
        :title="chat.error"
        @close="chat.error = ''"
      />

      <footer class="chat__composer">
        <el-input
          v-model="input"
          type="textarea"
          :rows="3"
          resize="none"
          maxlength="4000"
          show-word-limit
          :placeholder="placeholder"
          :disabled="chat.busy"
          @keydown.enter.exact.prevent="send"
        />
        <div class="chat__actions">
          <span class="chat__hint">Enter 发送 / Shift+Enter 换行</span>
          <el-button type="primary" :loading="chat.sending" :disabled="chat.busy" @click="send">
            发送
          </el-button>
        </div>
      </footer>
    </section>

    <TaskPanel
      v-if="chat.panelOpen"
      :todos="chat.todos"
      :bg-tasks="chat.bgTasks"
      :timeline="chat.timeline"
      :tab="chat.panelTab"
      :running="chat.runStatus === 'RUNNING'"
      @update:tab="(value) => (chat.panelTab = value)"
      @refresh="chat.refreshTodos(); chat.refreshBgTasks()"
      @close="chat.panelOpen = false"
    />

    <ApprovalDialog
      v-if="chat.approval"
      :approval="chat.approval"
      @decide="onDecide"
      @expired="onExpired"
    />
  </div>
</template>

<style scoped>
.chat {
  display: flex;
  height: 100%;
  min-height: 0;
  background: var(--aida-bg);
}

.chat__main {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
}

.chat__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 20px;
  border-bottom: 1px solid #e5e7eb;
  background: #fff;
}

.chat__title {
  font-size: 14px;
  font-weight: 600;
  color: #1f2937;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.chat__status {
  display: flex;
  align-items: center;
  gap: 8px;
}

.chat__list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 20px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

/*
 * 关键：flex 列容器里的子项默认可压缩（flex-shrink: 1）。
 * 消息一多、工具卡片一高，卡片就会被压扁并因 overflow:hidden 被截断，
 * 表现为"内容显示不全 / 看起来什么都没有"。列表里的每一项都必须不被压缩。
 */
.chat__list > * {
  flex: 0 0 auto;
}

.chat__empty {
  margin: auto;
  text-align: center;
  color: #6b7280;
  font-size: 13px;
  line-height: 1.9;
}

.chat__error {
  margin: 0 20px 8px;
}

.chat__composer {
  padding: 12px 20px 18px;
  border-top: 1px solid #e5e7eb;
  background: #fff;
}

.chat__actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 8px;
}

.chat__hint {
  font-size: 12px;
  color: #9ca3af;
}

.chat__notice {
  align-self: center;
  max-width: 80%;
  padding: 6px 12px;
  border-radius: 999px;
  font-size: 12px;
  line-height: 1.6;
  text-align: center;
  word-break: break-word;
}

.chat__notice--error {
  background: #fef2f2;
  color: #b91c1c;
  border: 1px solid #fecaca;
}

.chat__notice--info {
  background: #f1f5f9;
  color: #475569;
  border: 1px solid #e2e8f0;
}

.chat__error-body {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
</style>
