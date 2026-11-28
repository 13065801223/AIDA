<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createPermRule, getMcpPolicy, listPermRules, listToolDefaults, removePermRule,
  reorderPermRules, updatePermRule,
  type McpPolicy, type PermRule, type ToolDefault,
} from '@/api/permission'

/**
 * 权限规则页（M5-P1）。
 *
 * 两个刻意的做法：
 * 1. 规则列表**没有用 el-table**：原生 HTML5 拖拽需要拿到行的 drag 事件，
 *    el-table 把它封装掉了；换成 CSS Grid 行后拖拽、排序都直接可控，
 *    也省掉一个 sortablejs 依赖。
 * 2. 拖拽只在本地重排，松手才提交一次 `PUT /permissions/rules/order`：
 *    逐行 PUT 会让中间态出现"两条规则同优先级"，判定那一刻可能命错规则。
 */

const rules = ref<PermRule[]>([])
const tools = ref<ToolDefault[]>([])
const mcp = ref<McpPolicy | null>(null)
const loading = ref(false)
const saving = ref(false)
const dragIndex = ref(-1)
const overIndex = ref(-1)

const LEVEL_TEXT: Record<string, string> = {
  ALLOW: '直接执行',
  CONFIRM: '需要确认',
  DENY: '直接拒绝',
}

const LEVEL_TAG: Record<string, string> = {
  ALLOW: 'success',
  CONFIRM: 'warning',
  DENY: 'danger',
}

const createDialog = reactive({
  visible: false,
  toolName: '',
  level: 'CONFIRM',
  pattern: '',
  entryScope: 'ALL',
})

const editDialog = reactive({
  visible: false,
  id: '',
  pattern: '',
  level: 'CONFIRM',
})

const toolNames = computed(() => tools.value.map((item) => item.name))

async function load() {
  loading.value = true
  try {
    const [list, defaults, policy] = await Promise.all([
      listPermRules(),
      listToolDefaults(),
      getMcpPolicy(),
    ])
    rules.value = list
    tools.value = defaults
    mcp.value = policy
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '加载失败')
  } finally {
    loading.value = false
  }
}

function openCreate() {
  createDialog.toolName = ''
  createDialog.level = 'CONFIRM'
  createDialog.pattern = ''
  createDialog.entryScope = 'ALL'
  createDialog.visible = true
}

async function submitCreate() {
  if (!createDialog.toolName.trim()) {
    ElMessage.warning('请填写工具名（* 表示全部工具）')
    return
  }
  saving.value = true
  try {
    await createPermRule({
      toolName: createDialog.toolName.trim(),
      level: createDialog.level,
      pattern: createDialog.pattern,
      entryScope: createDialog.entryScope,
      // 新规则排到最后：优先级的含义是"越小越先命中"，新规则不该抢在最前面
      priority: (rules.value.at(-1)?.priority ?? 0) + 10,
    })
    ElMessage.success('已新增，下一次工具判定立即生效')
    createDialog.visible = false
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '保存失败')
  } finally {
    saving.value = false
  }
}

function openEdit(rule: PermRule) {
  editDialog.id = rule.id
  editDialog.pattern = rule.pattern
  editDialog.level = rule.level
  editDialog.visible = true
}

async function submitEdit() {
  saving.value = true
  try {
    await updatePermRule(editDialog.id, {
      pattern: editDialog.pattern,
      level: editDialog.level,
    })
    ElMessage.success('已更新')
    editDialog.visible = false
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '更新失败')
  } finally {
    saving.value = false
  }
}

async function changeLevel(rule: PermRule, level: string) {
  try {
    await updatePermRule(rule.id, { level })
    rule.level = level
    ElMessage.success('已更新级别')
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '更新失败')
    await load()
  }
}

async function toggleEnabled(rule: PermRule, enabled: boolean) {
  try {
    await updatePermRule(rule.id, { enabled })
    rule.enabled = enabled
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '更新失败')
    await load()
  }
}

async function removeRule(rule: PermRule) {
  try {
    await ElMessageBox.confirm(
      `删除后「${rule.toolName}」不再受这条规则约束（走工具默认级别）。确定？`,
      '删除规则',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await removePermRule(rule.id)
    ElMessage.success('已删除（软删，可恢复）')
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '删除失败')
  }
}

function onDragStart(index: number) {
  dragIndex.value = index
}

function onDragOver(index: number, event: DragEvent) {
  event.preventDefault()
  overIndex.value = index
}

async function onDrop(index: number) {
  const from = dragIndex.value
  dragIndex.value = -1
  overIndex.value = -1
  if (from < 0 || from === index) return
  const next = [...rules.value]
  const [moved] = next.splice(from, 1)
  next.splice(index, 0, moved)
  rules.value = next
  try {
    await reorderPermRules(next.map((item) => item.id))
    ElMessage.success('顺序已保存')
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '排序保存失败')
    await load()
  }
}

function onDragEnd() {
  dragIndex.value = -1
  overIndex.value = -1
}

onMounted(load)
</script>

<template>
  <div class="perm">
    <header class="perm__head">
      <div>
        <h2>权限规则</h2>
        <p class="perm__hint">
          从上到下依次判定，<b>越靠上越优先</b>。规则改动下一次工具调用立即生效（判定链不回缓存）。
        </p>
      </div>
      <div class="perm__actions">
        <el-button text :loading="loading" @click="load">刷新</el-button>
        <el-button type="primary" @click="openCreate">新增规则</el-button>
      </div>
    </header>

    <el-card shadow="never" class="perm__card">
      <template #header>
        <div class="perm__card-head">
          <span>规则列表</span>
          <span class="perm__hint">拖动行可调整优先级</span>
        </div>
      </template>

      <div class="rule rule--header">
        <span />
        <span>工具</span>
        <span>匹配模式（正则，空=全部）</span>
        <span>级别</span>
        <span>入口</span>
        <span>优先级</span>
        <span>启用</span>
        <span>操作</span>
      </div>

      <div
        v-for="(rule, index) in rules"
        :key="rule.id"
        class="rule"
        :class="{ 'rule--dragging': dragIndex === index, 'rule--over': overIndex === index }"
        draggable="true"
        @dragstart="onDragStart(index)"
        @dragover="onDragOver(index, $event)"
        @drop.prevent="onDrop(index)"
        @dragend="onDragEnd"
      >
        <span class="rule__grip" title="拖动排序">⋮⋮</span>
        <span class="rule__tool">
          {{ rule.toolName }}
          <el-tag v-if="rule.source === 'BUILTIN'" size="small" effect="plain" type="info">内置</el-tag>
        </span>
        <span class="rule__pattern">{{ rule.pattern || '—' }}</span>
        <span>
          <el-select
            :model-value="rule.level"
            size="small"
            @change="(value: string) => changeLevel(rule, value)"
          >
            <el-option label="直接执行" value="ALLOW" />
            <el-option label="需要确认" value="CONFIRM" />
            <el-option label="直接拒绝" value="DENY" />
          </el-select>
        </span>
        <span class="rule__scope">{{ rule.entryScope }}</span>
        <span class="rule__priority">{{ rule.priority }}</span>
        <span>
          <el-switch
            :model-value="rule.enabled"
            size="small"
            @change="(value: boolean) => toggleEnabled(rule, value)"
          />
        </span>
        <span class="rule__ops">
          <el-button text size="small" @click="openEdit(rule)">编辑</el-button>
          <el-button text type="danger" size="small" @click="removeRule(rule)">删除</el-button>
        </span>
      </div>

      <el-empty v-if="!rules.length && !loading" description="还没有规则，工具按默认级别判定" />
    </el-card>

    <el-card shadow="never" class="perm__card">
      <template #header>工具默认级别（规则未命中时使用）</template>
      <el-table :data="tools" size="small" max-height="320">
        <el-table-column prop="name" label="工具" width="220" />
        <el-table-column label="默认级别" width="140">
          <template #default="{ row }">
            <el-tag :type="LEVEL_TAG[row.level] as any" effect="light" size="small">
              {{ LEVEL_TEXT[row.level] || row.level }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="reason" label="说明" min-width="320" />
      </el-table>
    </el-card>

    <el-card v-if="mcp" shadow="never" class="perm__card">
      <template #header>外部 MCP 工具策略</template>
      <p class="perm__hint">
        白名单里的工具免确认，高危动作（删除/执行/关机/读环境变量）一律拒绝且不可被规则覆盖。
        修改白名单属于部署配置（<code>AIDA_MCP_ALLOW_TOOLS</code>），不在界面上改。
      </p>
      <div class="perm__mcp">
        <div>
          <div class="perm__label">免确认白名单</div>
          <div v-if="mcp.allowTools.length" class="perm__tags">
            <el-tag v-for="item in mcp.allowTools" :key="item" size="small" type="success" effect="plain">
              {{ item }}
            </el-tag>
          </div>
          <span v-else class="perm__hint">未配置（所有外部工具都需确认）</span>
        </div>
        <div>
          <div class="perm__label">高危语义（内置 deny）</div>
          <div class="perm__tags">
            <el-tag v-for="item in mcp.denyPatterns" :key="item" size="small" type="danger" effect="plain">
              {{ item }}
            </el-tag>
          </div>
        </div>
      </div>
    </el-card>

    <el-dialog v-model="createDialog.visible" title="新增规则" width="480px">
      <el-form label-width="90px">
        <el-form-item label="工具名">
          <el-select
            v-model="createDialog.toolName"
            filterable
            allow-create
            default-first-option
            placeholder="选已有工具，或直接输入（* 表示全部）"
            style="width: 100%"
          >
            <el-option label="*（全部工具）" value="*" />
            <el-option v-for="name in toolNames" :key="name" :label="name" :value="name" />
          </el-select>
        </el-form-item>
        <el-form-item label="级别">
          <el-select v-model="createDialog.level" style="width: 100%">
            <el-option label="直接执行" value="ALLOW" />
            <el-option label="需要确认" value="CONFIRM" />
            <el-option label="直接拒绝" value="DENY" />
          </el-select>
        </el-form-item>
        <el-form-item label="匹配模式">
          <el-input v-model="createDialog.pattern" placeholder="正则，对命令/路径/入参 JSON 匹配；空=全部" />
        </el-form-item>
        <el-form-item label="入口">
          <el-select v-model="createDialog.entryScope" style="width: 100%">
            <el-option label="全部入口" value="ALL" />
            <el-option label="网页" value="WEB" />
            <el-option label="定时任务" value="SCHEDULE" />
            <el-option label="微信" value="WECHAT" />
            <el-option label="QQ" value="QQ" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitCreate">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="editDialog.visible" title="编辑规则" width="480px">
      <el-form label-width="90px">
        <el-form-item label="级别">
          <el-select v-model="editDialog.level" style="width: 100%">
            <el-option label="直接执行" value="ALLOW" />
            <el-option label="需要确认" value="CONFIRM" />
            <el-option label="直接拒绝" value="DENY" />
          </el-select>
        </el-form-item>
        <el-form-item label="匹配模式">
          <el-input v-model="editDialog.pattern" placeholder="正则；空=匹配该工具的全部调用" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitEdit">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.perm {
  display: flex;
  flex-direction: column;
  gap: 16px;
  padding: 20px;
}

.perm__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}

.perm__head h2 {
  margin: 0 0 6px;
}

.perm__hint {
  margin: 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.perm__actions {
  display: flex;
  gap: 8px;
}

.perm__card {
  border-radius: 10px;
}

.perm__card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.perm__label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 6px;
}

.perm__tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.perm__mcp {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.rule {
  display: grid;
  grid-template-columns: 24px 1.4fr 2fr 130px 90px 80px 70px 130px;
  align-items: center;
  gap: 8px;
  padding: 8px 4px;
  border-bottom: 1px solid var(--el-border-color-lighter);
  font-size: 13px;
}

.rule--header {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  background: var(--el-fill-color-light);
  border-radius: 6px;
}

.rule--dragging {
  opacity: 0.4;
}

.rule--over {
  box-shadow: inset 0 2px 0 var(--el-color-primary);
}

.rule__grip {
  cursor: grab;
  color: var(--el-text-color-placeholder);
  user-select: none;
}

.rule__tool {
  display: flex;
  align-items: center;
  gap: 6px;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
}

.rule__pattern {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  color: var(--el-text-color-regular);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rule__scope,
.rule__priority {
  color: var(--el-text-color-secondary);
}

.rule__ops {
  display: flex;
  gap: 2px;
}
</style>
