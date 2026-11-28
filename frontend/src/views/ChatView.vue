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
import { activateModel, getActiveModel, listModels, setSessionPermission, type ModelView } from '@/run/api'
import { listSkills, type SkillView } from '@/api/skill'
import {
  MAX_ATTACHMENTS,
  formatSize,
  limitOf,
  prepareAttachment,
  revoke,
  uploadAttachment,
  validate,
  type ChatAttachment,
} from '@/chat/attachments'

const chat = useChatStore()
const router = useRouter()
const input = ref('')
const listRef = ref<HTMLElement | null>(null)
const fileInput = ref<HTMLInputElement | null>(null)

// M3.5：待发送附件（上传中也能看到进度；失败的留在列表里可重试）
const pending = ref<ChatAttachment[]>([])
// 图片能力三态：null=未确认 / SUPPORTED|VISION_ONLY=支持 / UNSUPPORTED=不支持。
// 未确认时**放行**：后端打开聊天页时已顺手探测过一次，"没探测过"不等于"不支持"，
// 因为后者会让"我刚换成多模态模型"的用户看到一个无法解释的禁用按钮。
const visionState = ref<string | null>(null)
const activeModelName = ref('')
// 当前对话模型 + 可切换的 chat 模型列表（下拉直接切默认模型，下一条消息生效）
const activeModelId = ref('')
const chatModels = ref<ModelView[]>([])
const switching = ref(false)
const visionAvailable = computed(() =>
  visionState.value === null
  || visionState.value === 'SUPPORTED'
  || visionState.value === 'VISION_ONLY')
const currentModel = computed(
  () => chatModels.value.find((row) => row.id === activeModelId.value) ?? null,
)

/**
 * 会话权限档位（M5-P1）：与渠道页同一套三档，判定仍在 Java。
 * 默认 STRICT——未显式选择时绝不放宽。
 */
const permissionMode = computed(() => chat.currentSession?.permissionMode || 'STRICT')

/**
 * 技能选择（M5-P2 续）：只列启用的；选中 = 这一轮把全文预注入。
 * 不选也能用——目录照样在系统提示里，模型会自己判断要不要 load_skill。
 */
const availableSkills = ref<SkillView[]>([])
const selectedSkills = ref<string[]>([])

async function loadSkills() {
  try {
    availableSkills.value = (await listSkills()).filter((item) => item.enabled)
  } catch {
    // 技能库拿不到不影响聊天
  }
}

const MODE_TEXT: Record<string, string> = {
  STRICT: '严格审批',
  TRUSTED: '免审批',
  READONLY: '只读',
}

async function changePermission(mode: string) {
  const session = chat.currentSession
  if (!session) return
  if (mode === 'TRUSTED') {
    try {
      await ElMessageBox.confirm(
        '开启后，本会话中需要确认的操作将不再弹窗，直接执行并写入审计。确定？',
        '开启免审批',
        { type: 'warning', confirmButtonText: '开启', cancelButtonText: '取消' },
      )
    } catch {
      return
    }
  }
  try {
    const updated = await setSessionPermission(session.id, mode)
    // 就地更新列表里的那一条：重新拉整张会话表会让当前 run 的流断掉
    const index = chat.sessions.findIndex((item) => item.id === session.id)
    if (index >= 0) chat.sessions.splice(index, 1, { ...chat.sessions[index], ...updated })
    ElMessage.success(`已切换为${MODE_TEXT[mode] || mode}，下一条消息即生效`)
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '切换失败')
  }
}

/** 拉可选的 chat 模型（禁用/软删的不会出现在这里）。 */
async function loadChatModels() {
  try {
    const rows = await listModels()
    chatModels.value = rows.filter((row) => row.purpose === 'chat' && row.enabled)
    // 兜底：列表本身带 isDefault，即使 /models/active 那一枪没打中，
    // 下拉也不会停在"选择模型"的空态上（用户会以为没配置模型）
    const current = chatModels.value.find((row) => row.isDefault)
    if (current && !activeModelId.value) {
      activeModelId.value = current.id
    }
  } catch {
    // 列表拿不到不影响聊天本身，下拉留空即可
  }
}

async function switchModel(id: string) {
  if (!id || id === activeModelId.value) {
    return
  }
  switching.value = true
  try {
    const active = await activateModel(id)
    activeModelId.value = id
    if (active) {
      activeModelName.value = active.model
      visionState.value = active.visionState
    }
    ElMessage.success(`已切换到「${currentModel.value?.name || id}」，下一条消息生效`)
    await loadChatModels()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
    // 失败就把下拉退回原值，避免界面显示"已切换"其实没切
    const active = await getActiveModel().catch(() => null)
    if (active) {
      activeModelId.value = active.id
    }
  } finally {
    switching.value = false
  }
}

const visionHint = computed(() => {
  if (visionState.value === 'UNSUPPORTED') {
    return `当前模型 ${activeModelName.value} 不支持图片：可发 PDF / Word / Excel，或到「模型设置」点「检测图片能力」`
  }
  if (visionState.value === null) {
    return '该模型的图片能力未确认（会在首次加载时自动检测），也可到「模型设置」手动检测'
  }
  return ''
})
const dragOver = ref(false)

const uploading = computed(() => pending.value.some((item) => item.status === 'uploading'))
const readyCount = computed(() => pending.value.filter((item) => item.status === 'ready').length)
const canSend = computed(() =>
  !chat.busy && !uploading.value && (input.value.trim().length > 0 || readyCount.value > 0),
)
const attachLimitHint = computed(() => `最多 ${MAX_ATTACHMENTS} 个 · 图片 ≤ ${formatSize(limitOf('image'))} · 文档 ≤ ${formatSize(limitOf('pdf'))}`)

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
  chat.busy ? '上一条还在执行…' : '说点什么，比如「打开记事本」或「看看这张图里写了什么」',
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

// ---------------------------------------------------------------- 附件
function pickFiles() {
  fileInput.value?.click()
}

async function addFiles(files: File[]) {
  for (const file of files) {
    const reason = validate(file, pending.value.length, visionAvailable.value)
    if (reason) {
      ElMessage.warning(reason)
      continue
    }
    try {
      const attachment = await prepareAttachment(file)
      pending.value = [...pending.value, attachment]
      void startUpload(attachment)
    } catch (error) {
      ElMessage.error(error instanceof Error ? error.message : String(error))
    }
  }
}

function onFilesSelected(event: Event) {
  const target = event.target as HTMLInputElement
  const files = target.files ? Array.from(target.files) : []
  target.value = ''
  void addFiles(files)
}

function onPaste(event: ClipboardEvent) {
  const items = event.clipboardData?.items
  if (!items) {
    return
  }
  const files: File[] = []
  for (const item of items) {
    if (item.kind === 'file') {
      const file = item.getAsFile()
      if (file) {
        files.push(file)
      }
    }
  }
  if (files.length) {
    // 粘贴图片时不希望再把图片的"文件名"塞进输入框
    event.preventDefault()
    void addFiles(files)
  }
}

function onDrop(event: DragEvent) {
  dragOver.value = false
  const files = event.dataTransfer?.files ? Array.from(event.dataTransfer.files) : []
  if (files.length) {
    void addFiles(files)
  }
}

function removeAttachment(attachment: ChatAttachment) {
  revoke(attachment)
  pending.value = pending.value.filter((item) => item.key !== attachment.key)
}

/** 附件状态只走"替换元素"这一条路，保证 computed（如 canSend）一定重算。 */
function patchAttachment(key: string, patch: Partial<ChatAttachment>) {
  pending.value = pending.value.map((item) => (item.key === key ? { ...item, ...patch } : item))
}

async function startUpload(attachment: ChatAttachment) {
  await uploadAttachment(attachment, (patch) => patchAttachment(attachment.key, patch))
}

async function retryAttachment(attachment: ChatAttachment) {
  await startUpload(attachment)
}

function clearPending() {
  pending.value.forEach(revoke)
  pending.value = []
}

// ---------------------------------------------------------------- 发送
async function send() {
  const text = input.value.trim()
  if (uploading.value) {
    ElMessage.warning('还有附件在上传，稍等一下')
    return
  }
  if (pending.value.some((item) => item.status === 'error')) {
    ElMessage.warning('有附件上传失败：请重试或移除后再发送')
    return
  }
  if (!text && readyCount.value === 0) {
    return
  }
  const attachments = pending.value.filter((item) => item.status === 'ready')
  const skills = [...selectedSkills.value]
  input.value = ''
  selectedSkills.value = []
  const ok = await chat.send(text, attachments, skills)
  if (ok) {
    clearPending()
  } else if (chat.error && chat.errorCode !== 50003) {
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
  await loadSkills()
  // 能力探测（P3）：后端在 /models/active 里会顺手探一次，这里只负责呈现三态
  try {
    await loadChatModels()
    const active = await getActiveModel()
    if (active) {
      activeModelId.value = active.id
      activeModelName.value = active.model
      visionState.value = active.visionState
    }
  } catch {
    // 拿不到能力信息不阻塞聊天：按"未确认"处理（允许尝试，agent 侧兜底）
  }
  scrollToBottom()
})

onBeforeUnmount(() => {
  // 只关流，不取消 run：关闭页面不等于取消任务
  chat.closeStream()
  clearPending()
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
          <el-select
            v-if="chat.currentSession"
            :model-value="permissionMode"
            size="small"
            class="chat__mode"
            title="本会话的审批档位"
            @change="changePermission"
          >
            <el-option label="严格审批" value="STRICT" />
            <el-option label="免审批（自动批准+审计）" value="TRUSTED" />
            <el-option label="只读（拒绝改动）" value="READONLY" />
          </el-select>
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
              :attachments="item.attachments"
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

      <footer
        class="chat__composer"
        :class="{ 'chat__composer--drag': dragOver }"
        @dragover.prevent="dragOver = true"
        @dragleave="dragOver = false"
        @drop.prevent="onDrop"
      >
        <!-- 待发送附件：上传中显示进度，失败可重试，成功后显示大小 -->
        <div v-if="pending.length" class="chat__attachments">
          <div
            v-for="attachment in pending"
            :key="attachment.key"
            class="chat__attachment"
            :class="`chat__attachment--${attachment.status}`"
          >
            <el-image
              v-if="attachment.kind === 'image' && attachment.previewUrl"
              :src="attachment.previewUrl"
              :preview-src-list="[attachment.previewUrl]"
              fit="cover"
              preview-teleported
              class="chat__attachment-thumb"
            />
            <div v-else class="chat__attachment-icon">
              {{ attachment.name.split('.').pop()?.toUpperCase() || 'FILE' }}
            </div>
            <div class="chat__attachment-meta">
              <div class="chat__attachment-name" :title="attachment.name">{{ attachment.name }}</div>
              <div class="chat__attachment-sub">
                <template v-if="attachment.status === 'uploading'">上传中 {{ attachment.percent }}%</template>
                <template v-else-if="attachment.status === 'error'">{{ attachment.error }}</template>
                <template v-else>{{ formatSize(attachment.sizeBytes) }}</template>
              </div>
              <el-progress
                v-if="attachment.status === 'uploading'"
                :percentage="attachment.percent"
                :show-text="false"
                :stroke-width="2"
              />
            </div>
            <div class="chat__attachment-actions">
              <el-button
                v-if="attachment.status === 'error'"
                text
                size="small"
                @click="retryAttachment(attachment)"
              >
                重试
              </el-button>
              <el-button text size="small" @click="removeAttachment(attachment)">移除</el-button>
            </div>
          </div>
        </div>

        <el-input
          v-model="input"
          type="textarea"
          :rows="3"
          resize="none"
          maxlength="4000"
          show-word-limit
          :placeholder="placeholder"
          :disabled="chat.busy"
          @paste="onPaste"
          @keydown.enter.exact.prevent="send"
        />
        <!-- 当前模型 + 手动切换：切换的是"默认 chat 模型"，对下一条消息生效 -->
        <div class="chat__modelbar">
          <span class="chat__hint">当前模型</span>
          <el-select
            v-model="activeModelId"
            size="small"
            class="chat__model-select"
            :loading="switching"
            placeholder="选择模型"
            @change="switchModel"
          >
            <el-option
              v-for="model in chatModels"
              :key="model.id"
              :label="model.name"
              :value="model.id"
            />
          </el-select>
          <!-- 名称通常很短，真实 model 名单独显示：塞进下拉只会被截断成 Qwen/Qwen3… -->
          <span
            v-if="currentModel && currentModel.name !== currentModel.model"
            class="chat__hint"
            :title="currentModel.model"
          >
            {{ currentModel.model }}
          </span>
          <el-tag
            v-if="visionState === 'SUPPORTED' || visionState === 'VISION_ONLY'"
            size="small"
            type="success"
            effect="plain"
          >
            可看图
          </el-tag>
          <span v-if="!chatModels.length" class="chat__hint chat__hint--warn">
            未配置 chat 模型，去「模型设置」添加
          </span>
        </div>

        <div class="chat__actions">
          <div class="chat__tools">
            <el-button text size="small" :disabled="chat.busy" @click="pickFiles">附件</el-button>
            <el-select
              v-if="availableSkills.length"
              v-model="selectedSkills"
              multiple
              collapse-tags
              collapse-tags-tooltip
              size="small"
              class="chat__skills"
              placeholder="技能（本轮预加载）"
            >
              <el-option
                v-for="item in availableSkills"
                :key="item.id"
                :label="item.name"
                :value="item.id"
              />
            </el-select>
            <span v-if="visionHint" class="chat__hint chat__hint--warn">{{ visionHint }}</span>
            <span v-else class="chat__hint">{{ attachLimitHint }}</span>
          </div>
          <div class="chat__send">
            <span class="chat__hint">Enter 发送 / Shift+Enter 换行</span>
            <el-button type="primary" :loading="chat.sending" :disabled="!canSend" @click="send">
              发送
            </el-button>
          </div>
        </div>
        <input
          ref="fileInput"
          type="file"
          multiple
          hidden
          :accept="visionAvailable ? '.png,.jpg,.jpeg,.webp,.pdf,.docx,.xlsx' : '.pdf,.docx,.xlsx'"
          @change="onFilesSelected"
        />
        <div v-if="dragOver" class="chat__drop-hint">松开即可添加附件</div>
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

/* 技能多选：够放下两个 tag，再多就折叠 */
.chat__skills {
  width: 180px;
}

/* 档位下拉：窄一点，别把"取消/任务面板"挤走 */
.chat__mode {
  width: 150px;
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
  position: relative;
  padding: 12px 20px 18px;
  border-top: 1px solid #e5e7eb;
  background: #fff;
}

.chat__composer--drag {
  outline: 2px dashed #6366f1;
  outline-offset: -8px;
  background: #f5f3ff;
}

.chat__drop-hint {
  position: absolute;
  inset: 8px;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: 8px;
  background: rgba(99, 102, 241, 0.08);
  color: #4338ca;
  font-size: 13px;
  pointer-events: none;
}

.chat__attachments {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 10px;
}

.chat__attachment {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 260px;
  padding: 6px 8px;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  background: #fafafa;
}

.chat__attachment--error {
  border-color: #fecaca;
  background: #fef2f2;
}

.chat__attachment-thumb {
  flex: 0 0 40px;
  width: 40px;
  height: 40px;
  border-radius: 6px;
  cursor: zoom-in;
}

.chat__attachment-icon {
  flex: 0 0 40px;
  width: 40px;
  height: 40px;
  border-radius: 6px;
  display: flex;
  align-items: center;
  justify-content: center;
  background: #eef2ff;
  color: #4338ca;
  font-size: 11px;
  font-weight: 600;
}

.chat__attachment-meta {
  flex: 1;
  min-width: 0;
}

.chat__attachment-name {
  font-size: 12px;
  color: #1f2937;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.chat__attachment-sub {
  font-size: 11px;
  color: #6b7280;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.chat__attachment--error .chat__attachment-sub {
  color: #b91c1c;
}

.chat__attachment-actions {
  flex: 0 0 auto;
  display: flex;
  flex-direction: column;
}

.chat__modelbar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 8px;
}

.chat__model-select {
  width: 220px;
}

.chat__actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 8px;
  gap: 12px;
}

.chat__tools {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.chat__send {
  display: flex;
  align-items: center;
  gap: 10px;
}

.chat__hint {
  font-size: 12px;
  color: #9ca3af;
}

.chat__hint--warn {
  color: #b45309;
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
