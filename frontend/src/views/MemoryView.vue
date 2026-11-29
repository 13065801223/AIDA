<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  getCompaction,
  getTaskCard,
  listCompactions,
  listMemories,
  pinMemory,
  removeMemory,
  type CompactionEvent,
  type MemoryItem,
  type MemoryStats,
  type TaskCardView,
} from '@/api/memory'
import { listSessions, type SessionView } from '@/run/api'

/**
 * 记忆与上下文页（M5-P3）。
 *
 * 三个标签页回答同一个问题："模型为什么这样回答"——
 * 长期记忆是它记得什么，压缩记录是它还看得见什么，任务卡是它不能忘什么。
 * 压缩记录做成"压缩前/后"两列对照，是因为只看"压缩了 1 次"等于没说。
 */

const tab = ref<'memory' | 'compaction' | 'taskcard'>('memory')

const kinds = [
  { value: 'ALL', label: '全部' },
  { value: 'FACT', label: '事实' },
  { value: 'PREFERENCE', label: '偏好' },
  { value: 'EVENT', label: '事件' },
]

const memories = ref<MemoryItem[]>([])
const stats = ref<MemoryStats>({ total: 0, byKind: {}, pinned: 0 })
const loading = ref(false)
const filter = reactive({ kind: 'ALL', q: '' })

const compactions = ref<CompactionEvent[]>([])
const compactionLoading = ref(false)
const sessions = ref<SessionView[]>([])
const sessionFilter = ref('')

const detail = reactive({ visible: false, loading: false, data: null as CompactionEvent | null })

const taskCardSession = ref('')
const taskCard = ref<TaskCardView | null>(null)
const taskCardLoading = ref(false)

const grouped = computed(() => {
  const map: Record<string, MemoryItem[]> = { FACT: [], PREFERENCE: [], EVENT: [] }
  for (const item of memories.value) {
    ;(map[item.kind] || (map[item.kind] = [])).push(item)
  }
  return map
})

const kindLabel = (kind: string) => kinds.find((item) => item.value === kind)?.label || kind

async function loadMemories() {
  loading.value = true
  try {
    const page = await listMemories({ kind: filter.kind, q: filter.q.trim() || undefined })
    memories.value = page.items
    stats.value = page.stats
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '加载失败')
  } finally {
    loading.value = false
  }
}

async function togglePin(item: MemoryItem) {
  try {
    await pinMemory(item.id, !item.pinned)
    item.pinned = !item.pinned
    stats.value.pinned += item.pinned ? 1 : -1
    ElMessage.success(item.pinned ? '已固定，不参与淘汰' : '已取消固定')
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '操作失败')
  }
}

async function drop(item: MemoryItem) {
  try {
    await ElMessageBox.confirm(
      '删除后这条记忆不再参与召回（数据库行保留为历史，可审计）。确认删除？',
      '删除记忆',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await removeMemory(item.id)
    memories.value = memories.value.filter((row) => row.id !== item.id)
    stats.value.total -= 1
    if (item.pinned) stats.value.pinned -= 1
    ElMessage.success('已删除')
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '删除失败')
  }
}

async function loadCompactions() {
  compactionLoading.value = true
  try {
    compactions.value = await listCompactions({ sessionId: sessionFilter.value || undefined })
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '加载失败')
  } finally {
    compactionLoading.value = false
  }
}

async function openDetail(row: CompactionEvent) {
  detail.visible = true
  detail.loading = true
  detail.data = null
  try {
    detail.data = await getCompaction(row.id)
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '读取失败')
  } finally {
    detail.loading = false
  }
}

async function loadTaskCard() {
  if (!taskCardSession.value) {
    taskCard.value = null
    return
  }
  taskCardLoading.value = true
  try {
    taskCard.value = await getTaskCard(taskCardSession.value)
  } catch (error) {
    taskCard.value = null
    ElMessage.error(error instanceof Error ? error.message : '读取失败')
  } finally {
    taskCardLoading.value = false
  }
}

function percent(before: number, after: number) {
  if (!before) return 0
  return Math.max(0, Math.min(100, Math.round((1 - after / before) * 100)))
}

async function loadSessions() {
  try {
    sessions.value = await listSessions(100)
  } catch {
    sessions.value = []
  }
}

onMounted(async () => {
  await Promise.all([loadMemories(), loadCompactions(), loadSessions()])
})

function onTabChange(name: string | number) {
  if (name === 'compaction' && !compactions.value.length) loadCompactions()
}
</script>

<template>
  <section class="memory">
    <header class="memory__head">
      <div>
        <h2>记忆与上下文</h2>
        <p class="memory__hint">
          长期记忆决定"记得什么"，压缩记录决定"还看得见什么"，任务卡决定"不能忘什么"。
        </p>
      </div>
      <div class="memory__stats">
        <el-tag type="info" effect="plain">共 {{ stats.total }} 条</el-tag>
        <el-tag type="success" effect="plain">固定 {{ stats.pinned }}</el-tag>
      </div>
    </header>

    <el-tabs v-model="tab" @tab-change="onTabChange">
      <el-tab-pane label="长期记忆" name="memory">
        <div class="memory__filters">
          <el-select v-model="filter.kind" style="width: 132px" @change="loadMemories">
            <el-option v-for="item in kinds" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
          <el-input
            v-model="filter.q"
            placeholder="按内容搜索（逐字匹配）"
            clearable
            style="max-width: 320px"
            @keyup.enter="loadMemories"
            @clear="loadMemories"
          />
          <el-button :loading="loading" @click="loadMemories">查询</el-button>
          <span class="memory__counts">
            <el-tag v-for="(count, kind) in stats.byKind" :key="kind" size="small" effect="plain">
              {{ kindLabel(String(kind)) }} {{ count }}
            </el-tag>
          </span>
        </div>

        <el-empty v-if="!loading && !memories.length" description="还没有沉淀记忆（对话几轮后会自动抽取）" />

        <div v-for="(rows, kind) in grouped" :key="kind">
          <template v-if="rows.length">
            <h3 class="memory__group">{{ kindLabel(String(kind)) }} · {{ rows.length }}</h3>
            <el-table :data="rows" size="small" border>
              <el-table-column prop="content" label="内容" min-width="380" show-overflow-tooltip />
              <el-table-column label="命中" width="70">
                <template #default="{ row }">{{ row.hits ?? 0 }}</template>
              </el-table-column>
              <el-table-column label="沉淀时间" width="170">
                <template #default="{ row }">{{ row.createdAt?.replace('T', ' ').slice(0, 19) }}</template>
              </el-table-column>
              <el-table-column label="固定" width="80">
                <template #default="{ row }">
                  <el-switch :model-value="row.pinned" size="small" @change="togglePin(row)" />
                </template>
              </el-table-column>
              <el-table-column label="操作" width="80">
                <template #default="{ row }">
                  <el-button link type="danger" size="small" @click="drop(row)">删除</el-button>
                </template>
              </el-table-column>
            </el-table>
          </template>
        </div>
      </el-tab-pane>

      <el-tab-pane label="压缩记录" name="compaction">
        <div class="memory__filters">
          <el-select
            v-model="sessionFilter"
            placeholder="全部会话"
            clearable
            filterable
            style="width: 280px"
            @change="loadCompactions"
          >
            <el-option v-for="item in sessions" :key="item.id" :label="item.title || item.id" :value="item.id" />
          </el-select>
          <el-button :loading="compactionLoading" @click="loadCompactions">刷新</el-button>
          <span class="memory__hint">一条压缩一行；点"对照"看压缩前后丢掉了什么。</span>
        </div>

        <el-empty v-if="!compactionLoading && !compactions.length" description="还没有压缩记录" />

        <el-table v-else :data="compactions" size="small" border>
          <el-table-column label="时间" width="170">
            <template #default="{ row }">{{ row.createdAt?.replace('T', ' ').slice(0, 19) }}</template>
          </el-table-column>
          <el-table-column prop="layerName" label="层级" width="120" />
          <el-table-column prop="trigger" label="触发" width="120" />
          <el-table-column label="消息 前→后" width="130">
            <template #default="{ row }">{{ row.beforeMessages }} → {{ row.afterMessages }}</template>
          </el-table-column>
          <el-table-column label="token 前→后" width="150">
            <template #default="{ row }">{{ row.tokensBefore }} → {{ row.tokensAfter }}</template>
          </el-table-column>
          <el-table-column label="省下" width="90">
            <template #default="{ row }">{{ percent(row.tokensBefore, row.tokensAfter) }}%</template>
          </el-table-column>
          <el-table-column prop="droppedMessages" label="丢弃" width="70" />
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="openDetail(row)">对照</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="任务卡" name="taskcard">
        <div class="memory__filters">
          <el-select
            v-model="taskCardSession"
            placeholder="选择会话"
            filterable
            style="width: 320px"
            @change="loadTaskCard"
          >
            <el-option v-for="item in sessions" :key="item.id" :label="item.title || item.id" :value="item.id" />
          </el-select>
          <el-tag type="danger" effect="plain">不可压缩</el-tag>
          <span class="memory__hint">任务卡在压缩时会原样拼回上下文，模型每步也能看到它。</span>
        </div>

        <el-empty v-if="!taskCardSession" description="选一个会话查看它的任务卡" />
        <el-skeleton v-else-if="taskCardLoading" :rows="3" animated />
        <template v-else-if="taskCard && taskCard.taskCard">
          <el-card shadow="never" class="memory__card">
            <template #header>
              <div class="memory__card-head">
                <span>目标</span>
                <el-tag size="small" type="info" effect="plain">
                  更新于 {{ taskCard.updatedAt?.replace('T', ' ').slice(0, 19) || '未知' }}
                </el-tag>
              </div>
            </template>
            <p class="memory__goal">{{ taskCard.taskCard.goal || '(未抽取到目标)' }}</p>
            <div v-if="taskCard.taskCard.constraints?.length">
              <h4>已确认约束（不可压缩）</h4>
              <ul class="memory__constraints">
                <li v-for="(item, index) in taskCard.taskCard.constraints" :key="index">{{ item }}</li>
              </ul>
            </div>
            <el-empty v-else description="这条会话没有显式约束" :image-size="60" />
          </el-card>
        </template>
        <el-empty v-else description="这条会话还没有任务卡（发一条消息后生成）" />
      </el-tab-pane>
    </el-tabs>

    <el-drawer v-model="detail.visible" title="压缩前 / 后对照" size="520px">
      <el-skeleton v-if="detail.loading" :rows="6" animated />
      <template v-else-if="detail.data">
        <el-descriptions :column="1" border size="small">
          <el-descriptions-item label="层级">{{ detail.data.layerName }}</el-descriptions-item>
          <el-descriptions-item label="触发原因">{{ detail.data.trigger }}</el-descriptions-item>
          <el-descriptions-item label="消息条数">
            {{ detail.data.beforeMessages }} → {{ detail.data.afterMessages }}
            （丢弃 {{ detail.data.droppedMessages }}）
          </el-descriptions-item>
          <el-descriptions-item label="token">
            {{ detail.data.tokensBefore }} → {{ detail.data.tokensAfter }}
            （窗口 {{ detail.data.windowTokens }}）
          </el-descriptions-item>
          <el-descriptions-item v-if="detail.data.transcriptPath" label="完整转录">
            {{ detail.data.transcriptPath }}
          </el-descriptions-item>
        </el-descriptions>

        <h4 class="memory__section">被压缩掉的消息（摘要）</h4>
        <el-empty v-if="!detail.data.dropped?.length" description="这次只做了落盘/微压缩，没有丢弃消息" :image-size="60" />
        <ul v-else class="memory__dropped">
          <li v-for="(item, index) in detail.data.dropped" :key="index">
            <el-tag size="small" effect="plain">{{ item.role }}</el-tag>
            <span>{{ item.preview }}</span>
          </li>
        </ul>

        <h4 class="memory__section">任务卡（压缩后仍保留）</h4>
        <div v-if="detail.data.taskCard?.goal || detail.data.taskCard?.constraints?.length" class="memory__card-inline">
          <p class="memory__goal">{{ detail.data.taskCard?.goal }}</p>
          <ul class="memory__constraints">
            <li v-for="(item, index) in detail.data.taskCard?.constraints || []" :key="index">{{ item }}</li>
          </ul>
        </div>
        <el-empty v-else description="这次压缩没有任务卡快照" :image-size="60" />
      </template>
    </el-drawer>
  </section>
</template>

<style scoped>
.memory {
  padding: 20px 24px 40px;
  overflow: auto;
  height: 100%;
}

.memory__head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 16px;
}

.memory__head h2 {
  margin: 0 0 4px;
  font-size: 18px;
}

.memory__hint {
  margin: 0;
  color: #6b7280;
  font-size: 12px;
}

.memory__stats {
  display: flex;
  gap: 8px;
}

.memory__filters {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}

.memory__counts {
  display: flex;
  gap: 6px;
}

.memory__group {
  margin: 18px 0 8px;
  font-size: 13px;
  color: #374151;
}

.memory__card {
  max-width: 720px;
}

.memory__card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.memory__goal {
  margin: 0 0 8px;
  line-height: 1.6;
  white-space: pre-wrap;
}

.memory__constraints {
  margin: 8px 0 0;
  padding-left: 18px;
  line-height: 1.8;
}

.memory__section {
  margin: 20px 0 8px;
  font-size: 13px;
  color: #374151;
}

.memory__dropped {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.memory__dropped li {
  display: flex;
  gap: 8px;
  align-items: flex-start;
  font-size: 12px;
  color: #374151;
  line-height: 1.6;
}

.memory__card-inline {
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  padding: 12px;
}
</style>
