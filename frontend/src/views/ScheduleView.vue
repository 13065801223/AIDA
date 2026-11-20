<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createSchedule,
  deleteSchedule,
  listSchedules,
  openScheduleRunStream,
  previewCron,
  runScheduleNow,
  toggleSchedule,
  updateSchedule,
  type ScheduleView,
} from '@/task/api'

/**
 * 定时任务管理页。
 *
 * <p>"结果推送"用轮询实现：每 5 秒拉一次列表，发现某条任务的 lastRunId 变了，
 * 就自动打开结果抽屉并订阅那个 run 的事件流。没有为定时任务单独造一条 SSE
 * 通道——run 本来就是同一种东西，多开一条只会多一份要维护的协议。</p>
 */
const tasks = ref<ScheduleView[]>([])
const loading = ref(false)
const dialogVisible = ref(false)
const editing = ref<ScheduleView | null>(null)
const previewNext = ref<string[]>([])
const saving = ref(false)

const form = reactive({
  name: '',
  cron: '0 9 * * *',
  prompt: '',
  enabled: true,
})

const resultVisible = ref(false)
const resultTitle = ref('')
const resultText = ref('')
const resultStatus = ref('')
let resultController: AbortController | null = null
let timer: number | undefined
const seenRuns = new Set<string>()

const PRESETS = [
  { label: '每天 09:00', cron: '0 9 * * *' },
  { label: '每小时', cron: '0 * * * *' },
  { label: '工作日 09:30', cron: '30 9 * * 1-5' },
  { label: '每周一 10:00', cron: '0 10 * * 1' },
]

const title = computed(() => (editing.value ? '编辑定时任务' : '新建定时任务'))

async function load(quiet = false) {
  if (!quiet) {
    loading.value = true
  }
  try {
    const rows = await listSchedules()
    tasks.value = rows
    detectFinishedRuns(rows)
  } catch (error) {
    if (!quiet) {
      ElMessage.error(error instanceof Error ? error.message : String(error))
    }
  } finally {
    loading.value = false
  }
}

/** 发现"新完成的 run"就自动打开结果抽屉（这就是本页的"推送"）。 */
function detectFinishedRuns(rows: ScheduleView[]) {
  for (const row of rows) {
    if (!row.lastRunId || seenRuns.has(row.lastRunId)) {
      continue
    }
    seenRuns.add(row.lastRunId)
    // 首次加载只登记，不弹历史结果
    if (row.lastStatus === 'COMPLETED' || row.lastStatus === 'FAILED') {
      void openResult(row.lastRunId, row.name)
    }
  }
}

function openCreate() {
  editing.value = null
  form.name = ''
  form.cron = '0 9 * * *'
  form.prompt = ''
  form.enabled = true
  previewNext.value = []
  dialogVisible.value = true
}

function openEdit(task: ScheduleView) {
  editing.value = task
  form.name = task.name
  form.cron = task.cron
  form.prompt = task.prompt
  form.enabled = task.enabled
  previewNext.value = []
  dialogVisible.value = true
}

async function doPreview() {
  try {
    const result = await previewCron(form.cron)
    previewNext.value = result.next
  } catch (error) {
    previewNext.value = []
    ElMessage.error(error instanceof Error ? error.message : String(error))
  }
}

async function save() {
  if (!form.cron.trim() || !form.prompt.trim()) {
    ElMessage.warning('cron 与任务内容都要填')
    return
  }
  saving.value = true
  try {
    if (editing.value) {
      await updateSchedule(editing.value.id, { ...form })
    } else {
      await createSchedule({ ...form })
    }
    dialogVisible.value = false
    await load(true)
    ElMessage.success('已保存')
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  } finally {
    saving.value = false
  }
}

async function toggle(task: ScheduleView, enabled: boolean) {
  try {
    await toggleSchedule(task.id, enabled)
    await load(true)
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
    await load(true)
  }
}

async function remove(task: ScheduleView) {
  try {
    await ElMessageBox.confirm(`删除「${task.name}」后不再触发（数据保留，可恢复）`, '删除定时任务', {
      confirmButtonText: '删除',
      cancelButtonText: '取消',
      type: 'warning',
    })
  } catch {
    return
  }
  await deleteSchedule(task.id)
  await load(true)
}

async function runNow(task: ScheduleView) {
  try {
    await runScheduleNow(task.id)
    ElMessage.success('已投递，稍后自动打开结果')
    // 等派发完成：轮询到 lastRunId 变化即视为已启动
    const before = task.lastRunId
    for (let i = 0; i < 10; i++) {
      await new Promise((resolve) => setTimeout(resolve, 800))
      const rows = await listSchedules()
      tasks.value = rows
      const current = rows.find((row) => row.id === task.id)
      if (current?.lastRunId && current.lastRunId !== before) {
        await openResult(current.lastRunId, task.name)
        return
      }
    }
    ElMessage.warning('已投递，但 8 秒内没看到 run 启动，请稍后刷新')
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  }
}

async function openResult(runId: string, name: string) {
  resultController?.abort()
  resultVisible.value = true
  resultTitle.value = `执行结果：${name}`
  resultText.value = ''
  resultStatus.value = 'RUNNING'
  resultController = openScheduleRunStream(
    runId,
    (event, data) => {
      if (event === 'message.delta') {
        resultText.value += String(data.delta ?? '')
      } else if (event === 'tool.start') {
        resultText.value += `\n[tool] ${String(data.name ?? '')}\n`
      } else if (event === 'run.status') {
        resultStatus.value = String(data.status ?? 'RUNNING')
      } else if (event === 'run.completed') {
        resultStatus.value = 'COMPLETED'
      } else if (event === 'run.failed') {
        resultStatus.value = 'FAILED'
        resultText.value += `\n[失败] ${String(data.code ?? '')}：${String(data.message ?? '')}`
      }
    },
    () => {
      if (resultStatus.value === 'RUNNING') {
        resultStatus.value = 'UNKNOWN'
      }
    },
  )
}

onMounted(async () => {
  await load()
  // 首次加载后把已知 run 全部登记，避免一进页面就弹一堆历史结果
  tasks.value.forEach((row) => row.lastRunId && seenRuns.add(row.lastRunId))
  timer = window.setInterval(() => void load(true), 5000)
})

onBeforeUnmount(() => {
  if (timer) {
    window.clearInterval(timer)
  }
  resultController?.abort()
})
</script>

<template>
  <div class="schedule">
    <header class="schedule__head">
      <div>
        <h2 class="schedule__title">定时任务</h2>
        <p class="schedule__hint">
          到点自动执行并推送结果。cron 是 5 段式（分 时 日 月 周）；高危操作仍需在聊天页审批。
        </p>
      </div>
      <el-button type="primary" @click="openCreate">新建任务</el-button>
    </header>

    <el-table v-loading="loading" :data="tasks" class="schedule__table" empty-text="还没有定时任务">
      <el-table-column prop="name" label="名称" min-width="140" />
      <el-table-column label="cron" min-width="140">
        <template #default="{ row }">
          <code class="schedule__cron">{{ row.cron }}</code>
        </template>
      </el-table-column>
      <el-table-column label="下次执行" min-width="170">
        <template #default="{ row }">
          <span class="schedule__time">{{ row.nextRunAt ? row.nextRunAt.replace('T', ' ').slice(0, 19) : '已停用' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="上次结果" min-width="120">
        <template #default="{ row }">
          <el-tag v-if="row.lastStatus" size="small" :type="row.lastStatus === 'COMPLETED' ? 'success' : row.lastStatus === 'FAILED' ? 'danger' : 'info'" effect="light" round>
            {{ row.lastStatus }}
          </el-tag>
          <span v-else class="schedule__time">—</span>
        </template>
      </el-table-column>
      <el-table-column label="启用" width="90">
        <template #default="{ row }">
          <el-switch :model-value="row.enabled" @update:model-value="(value: string | number | boolean) => toggle(row, Boolean(value))" />
        </template>
      </el-table-column>
      <el-table-column label="操作" width="240" fixed="right">
        <template #default="{ row }">
          <el-button text size="small" @click="runNow(row)">立即执行</el-button>
          <el-button text size="small" :disabled="!row.lastRunId" @click="openResult(row.lastRunId, row.name)">
            看结果
          </el-button>
          <el-button text size="small" @click="openEdit(row)">编辑</el-button>
          <el-button text size="small" type="danger" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="title" width="560px">
      <el-form label-width="80px">
        <el-form-item label="名称">
          <el-input v-model="form.name" maxlength="120" placeholder="如：每日 Git 日报" />
        </el-form-item>
        <el-form-item label="cron">
          <el-input v-model="form.cron" maxlength="64" placeholder="0 9 * * *" />
          <div class="schedule__presets">
            <el-button v-for="preset in PRESETS" :key="preset.cron" text size="small" @click="form.cron = preset.cron">
              {{ preset.label }}
            </el-button>
            <el-button text size="small" type="primary" @click="doPreview">校验并预览</el-button>
          </div>
          <div v-if="previewNext.length" class="schedule__preview">
            接下来：{{ previewNext.map((t) => t.replace('T', ' ').slice(0, 16)).join(' / ') }}
          </div>
        </el-form-item>
        <el-form-item label="任务内容">
          <el-input
            v-model="form.prompt"
            type="textarea"
            :rows="4"
            maxlength="8000"
            placeholder="到点后发给 agent 的一句话，例如：把今天 Git 的提交整理成日报，存到桌面"
          />
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="form.enabled" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="resultVisible" :title="resultTitle" size="46%">
      <div class="schedule__result-head">
        <el-tag size="small" effect="light" round>{{ resultStatus }}</el-tag>
        <span class="schedule__time">结果同时保存在对应会话里</span>
      </div>
      <pre class="schedule__result">{{ resultText || '等待输出…' }}</pre>
    </el-drawer>
  </div>
</template>

<style scoped>
.schedule {
  height: 100%;
  overflow-y: auto;
  padding: 20px 24px 40px;
  background: var(--aida-bg);
}

.schedule__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 14px;
}

.schedule__title {
  margin: 0;
  font-size: 16px;
  color: #111827;
}

.schedule__hint {
  margin: 6px 0 0;
  font-size: 12px;
  color: #6b7280;
}

.schedule__table {
  background: #fff;
  border-radius: 10px;
}

.schedule__cron {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  color: #4338ca;
  background: #eef2ff;
  padding: 1px 6px;
  border-radius: 4px;
}

.schedule__time {
  font-size: 12px;
  color: #6b7280;
}

.schedule__presets {
  display: flex;
  flex-wrap: wrap;
  gap: 2px;
  margin-top: 4px;
}

.schedule__preview {
  font-size: 12px;
  color: #0f766e;
  margin-top: 4px;
}

.schedule__result-head {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 10px;
}

.schedule__result {
  background: #0f172a;
  color: #e2e8f0;
  border-radius: 8px;
  padding: 12px;
  font-size: 12px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
  margin: 0;
  max-height: calc(100vh - 180px);
  overflow: auto;
}
</style>
