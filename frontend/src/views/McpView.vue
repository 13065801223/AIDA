<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createServer,
  listServers,
  listTemplates,
  probeServer,
  removeServer,
  setServerAllowTools,
  setServerEnabled,
  updateServer,
  type McpDraft,
  type McpServer,
  type McpTemplate,
} from '@/api/mcp'

/**
 * MCP 服务页（M5-P2 续）。
 *
 * 三个刻意的设计：
 * 1. **只让选模板，不让手写 command**：command 是"在这台机器上执行命令"的入口，
 *    开放给终端用户等于开放 RCE。真要跑任意命令，走部署期 mcp.json。
 * 2. **Key 只写不读**：新增/修改时填一次，接口只回 `hasSecret`。
 *    修改时不填 = 保持原 Key，填了 = 覆盖（后端三态语义）。
 * 3. **测试连接在前，启用在后**：先探通再启用，避免"启用了但一直是 DOWN"。
 */

const servers = ref<McpServer[]>([])
const templates = ref<McpTemplate[]>([])
const loading = ref(false)
const saving = ref(false)
const probing = ref('')

const dialog = reactive({
  visible: false,
  id: '',
  templateKey: 'amap',
  displayName: '',
  apiKey: '',
  transport: 'stdio',
  command: '',
  args: '',
  url: '',
  allowTools: '',
  advanced: false,
})

const currentTemplate = computed(
  () => templates.value.find((item) => item.key === dialog.templateKey) ?? null,
)
const isCustom = computed(() => dialog.templateKey === 'custom')
const needsKey = computed(() => {
  const mode = currentTemplate.value?.authMode
  return mode === 'ENV' || mode === 'URL' || mode === 'HEADER'
})

function transportText(value: string) {
  if (value === 'http') return '远程 HTTP'
  if (value === 'sse') return '远程 SSE'
  return '本地进程'
}

function statusTag(server: McpServer) {
  if (!server.enabled) return { type: 'info' as const, text: '已停用' }
  if (server.lastStatus === 'UP') return { type: 'success' as const, text: '可用' }
  if (server.lastStatus === 'DOWN') return { type: 'danger' as const, text: '不可用' }
  return { type: 'warning' as const, text: '未测试' }
}

async function load() {
  loading.value = true
  try {
    const [rows, tpl] = await Promise.all([listServers(), listTemplates()])
    servers.value = rows
    templates.value = tpl
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '加载失败')
  } finally {
    loading.value = false
  }
}

function openCreate() {
  dialog.id = ''
  dialog.templateKey = 'amap'
  dialog.displayName = ''
  dialog.apiKey = ''
  dialog.transport = 'stdio'
  dialog.command = ''
  dialog.args = ''
  dialog.url = ''
  dialog.allowTools = ''
  dialog.advanced = false
  dialog.visible = true
}

function openEdit(server: McpServer) {
  dialog.id = server.id
  dialog.templateKey = server.templateKey
  dialog.displayName = server.displayName
  dialog.apiKey = ''          // 永远不回显；留空=保持原值
  dialog.transport = server.transport
  dialog.command = server.command
  dialog.args = (server.args || []).join(' ')
  dialog.url = server.url
  dialog.allowTools = (server.allowTools || []).join(',')
  dialog.advanced = true
  dialog.visible = true
}

function buildDraft(): McpDraft {
  const draft: McpDraft = {
    displayName: dialog.displayName.trim(),
    templateKey: dialog.templateKey,
    allowTools: dialog.allowTools,
  }
  if (dialog.apiKey.trim()) {
    draft.apiKey = dialog.apiKey.trim()
  }
  if (isCustom.value || dialog.advanced) {
    draft.transport = dialog.transport
    if (dialog.command.trim()) draft.command = dialog.command.trim()
    if (dialog.args.trim()) draft.args = dialog.args.trim().split(/\s+/)
    if (dialog.url.trim()) draft.url = dialog.url.trim()
  }
  return draft
}

async function submit() {
  saving.value = true
  try {
    if (dialog.id) {
      await updateServer(dialog.id, buildDraft())
      ElMessage.success('已保存')
    } else {
      const created = await createServer(buildDraft())
      ElMessage.success('已添加，建议先点「测试连接」')
      dialog.id = created.id
    }
    dialog.visible = false
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '保存失败')
  } finally {
    saving.value = false
  }
}

async function probe(server: McpServer) {
  probing.value = server.id
  try {
    const result = await probeServer(server.id)
    if (result.ok) {
      ElMessage.success(`连接成功，${result.tools.length} 个工具`)
    } else {
      ElMessage.error(`连接失败：${result.error || '未知原因'}`)
    }
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '测试失败')
  } finally {
    probing.value = ''
  }
}

async function toggle(server: McpServer, enabled: boolean) {
  try {
    await setServerEnabled(server.id, enabled)
    server.enabled = enabled
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '切换失败')
    await load()
  }
}

async function saveAllowTools(server: McpServer) {
  try {
    await setServerAllowTools(server.id, (server.allowTools || []).join(','))
    ElMessage.success('白名单已保存，下一次工具判定生效')
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '保存失败')
    await load()
  }
}

async function remove(server: McpServer) {
  try {
    await ElMessageBox.confirm(
      `删除后「${server.displayName}」的工具不再可用（软删，可恢复）。确定？`,
      '删除 MCP 服务',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await removeServer(server.id)
    ElMessage.success('已删除')
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '删除失败')
  }
}

onMounted(load)
</script>

<template>
  <div class="mcp">
    <header class="mcp__head">
      <div>
        <h2>MCP 服务</h2>
        <p class="mcp__hint">
          外部工具（地图、搜索、文档检索）。<b>密钥加密存库</b>，页面不再回显；
          改动下一条消息生效，不用重启。
        </p>
      </div>
      <div class="mcp__actions">
        <el-button text :loading="loading" @click="load">刷新</el-button>
        <el-button type="primary" @click="openCreate">添加服务</el-button>
      </div>
    </header>

    <el-card shadow="never" class="mcp__card">
      <el-table :data="servers" size="small" empty-text="还没有 MCP 服务">
        <el-table-column label="名称" min-width="180">
          <template #default="{ row }">
            <div class="mcp__name">{{ row.displayName }}</div>
            <div class="mcp__key">mcp__{{ row.serverKey }}__*</div>
          </template>
        </el-table-column>
        <el-table-column label="方式" width="110">
          <template #default="{ row }">{{ transportText(row.transport) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="160">
          <template #default="{ row }">
            <el-tag :type="statusTag(row).type" effect="light" size="small">
              {{ statusTag(row).text }}
            </el-tag>
            <span v-if="row.running" class="mcp__live">进程在跑 · {{ row.liveTools ?? 0 }} 工具</span>
          </template>
        </el-table-column>
        <el-table-column label="密钥" width="90">
          <template #default="{ row }">
            <el-tag :type="row.hasSecret ? 'success' : 'info'" effect="plain" size="small">
              {{ row.hasSecret ? '已配置' : '无需/未填' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="工具" min-width="240">
          <template #default="{ row }">
            <div v-if="!row.tools?.length" class="mcp__hint">未测试</div>
            <div v-else class="mcp__tools">
              <el-tag v-for="tool in row.tools" :key="tool.name" size="small" effect="plain">
                {{ tool.name }}
              </el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="启用" width="80">
          <template #default="{ row }">
            <el-switch
              :model-value="row.enabled"
              size="small"
              @change="(value: boolean) => toggle(row, value)"
            />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="220">
          <template #default="{ row }">
            <el-button text size="small" :loading="probing === row.id" @click="probe(row)">
              测试连接
            </el-button>
            <el-button text size="small" @click="openEdit(row)">编辑</el-button>
            <el-button text type="danger" size="small" @click="remove(row)">删除</el-button>
          </template>
        </el-table-column>
        <el-table-column type="expand" width="28">
          <template #default="{ row }">
            <div class="mcp__expand">
              <div>
                <div class="mcp__label">免确认白名单</div>
                <el-input
                  :model-value="(row.allowTools || []).join(',')"
                  size="small"
                  placeholder="如 amap__maps_geo,amap__maps_search；支持 amap__*"
                  @update:model-value="(value: string) => (row.allowTools = value.split(',').filter(Boolean))"
                />
                <el-button text size="small" type="primary" @click="saveAllowTools(row)">
                  保存白名单
                </el-button>
                <div class="mcp__hint">
                  白名单只是"免确认"，高危动作（删除/执行/读环境变量）仍被内置规则拒绝且不可覆盖。
                </div>
              </div>
              <div v-if="row.lastError" class="mcp__error">最近错误：{{ row.lastError }}</div>
              <div class="mcp__hint">
                启动配置：{{ row.command || '—' }} {{ (row.args || []).join(' ') }}
                <span v-if="row.url">· {{ row.url }}</span>
              </div>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog
      v-model="dialog.visible"
      :title="dialog.id ? '编辑 MCP 服务' : '添加 MCP 服务'"
      width="560px"
    >
      <el-form label-width="96px">
        <el-form-item label="模板">
          <el-select v-model="dialog.templateKey" style="width: 100%" :disabled="!!dialog.id">
            <el-option
              v-for="item in templates"
              :key="item.key"
              :label="`${item.displayName}（${transportText(item.transport)}）`"
              :value="item.key"
            />
          </el-select>
          <div v-if="currentTemplate" class="mcp__hint">{{ currentTemplate.description }}</div>
        </el-form-item>
        <el-form-item label="显示名">
          <el-input v-model="dialog.displayName" :placeholder="currentTemplate?.displayName || '如 高德地图'" />
        </el-form-item>
        <el-form-item v-if="needsKey" label="API Key">
          <el-input
            v-model="dialog.apiKey"
            show-password
            :placeholder="dialog.id ? '留空 = 保持原 Key' : '只写不读，加密存储'"
          />
          <div v-if="currentTemplate?.secretName" class="mcp__hint">
            将写入环境变量 {{ currentTemplate.secretName }}
          </div>
          <div v-else class="mcp__hint">将替换地址/请求头里的 {key} 占位符</div>
        </el-form-item>
        <el-form-item label="免确认">
          <el-input v-model="dialog.allowTools" placeholder="可选，逗号分隔，如 amap__maps_geo,amap__*" />
        </el-form-item>
        <el-form-item>
          <el-button text size="small" @click="dialog.advanced = !dialog.advanced">
            {{ dialog.advanced ? '收起高级项' : '高级项（自定义启动器/地址）' }}
          </el-button>
        </el-form-item>
        <template v-if="dialog.advanced || isCustom">
          <el-form-item label="传输">
            <el-select v-model="dialog.transport" style="width: 100%">
              <el-option label="本地进程（stdio）" value="stdio" />
              <el-option label="远程 HTTP" value="http" />
              <el-option label="远程 SSE" value="sse" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="dialog.transport === 'stdio'" label="启动器">
            <el-input v-model="dialog.command" placeholder="npx / node / uvx（不允许 shell 片段）" />
            <el-input
              v-model="dialog.args"
              class="mcp__mt"
              placeholder="参数，空格分隔，如 -y @upstash/context7-mcp@4.9.1"
            />
          </el-form-item>
          <el-form-item v-else label="服务地址">
            <el-input v-model="dialog.url" placeholder="https://... 可用 {key} 占位" />
          </el-form-item>
        </template>
      </el-form>
      <template #footer>
        <el-button @click="dialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.mcp {
  display: flex;
  flex-direction: column;
  gap: 16px;
  padding: 20px;
}

.mcp__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}

.mcp__head h2 {
  margin: 0 0 6px;
}

.mcp__hint {
  margin: 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.mcp__label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 6px;
}

.mcp__actions {
  display: flex;
  gap: 8px;
}

.mcp__card {
  border-radius: 10px;
}

.mcp__name {
  font-weight: 600;
}

.mcp__key {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.mcp__live {
  margin-left: 8px;
  font-size: 12px;
  color: var(--el-color-success);
}

.mcp__tools {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.mcp__expand {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 8px 12px;
}

.mcp__error {
  font-size: 12px;
  color: var(--el-color-danger);
  word-break: break-all;
}

.mcp__mt {
  margin-top: 6px;
}
</style>
