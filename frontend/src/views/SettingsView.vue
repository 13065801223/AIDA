<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createModel,
  deleteModel,
  listModels,
  markModelVision,
  probeModel,
  updateModel,
  type ModelRequest,
  type ModelView,
} from '@/run/api'

const models = ref<ModelView[]>([])
const loading = ref(false)
const saving = ref(false)
const editingId = ref('')
// 正在探测的行 id（按钮 loading）
const probing = ref('')

const VISION_OPTIONS = [
  { label: '未检测', value: '' },
  { label: '支持图片', value: 'SUPPORTED' },
  { label: '仅图片（与工具冲突）', value: 'VISION_ONLY' },
  { label: '不支持图片', value: 'UNSUPPORTED' },
]
const VISION_TAG: Record<string, 'success' | 'warning' | 'danger'> = {
  SUPPORTED: 'success',
  VISION_ONLY: 'warning',
  UNSUPPORTED: 'danger',
}
const VISION_TEXT: Record<string, string> = {
  SUPPORTED: '支持',
  VISION_ONLY: '仅图片',
  UNSUPPORTED: '不支持',
}

/**
 * 探测图片能力：后端用这张模型自己的 baseUrl/apiKey 发一次"读图上字符"的小请求。
 * 结论明确才写库；UNKNOWN 只提示原因，不动已有标记。
 */
async function probe(row: ModelView) {
  probing.value = row.id
  try {
    const result = await probeModel(row.id)
    if (result.state === 'UNKNOWN') {
      ElMessage.warning(`未能判定（${result.detail}）`)
    } else {
      ElMessage.success(result.detail)
    }
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  } finally {
    probing.value = ''
  }
}

/**
 * 删除（软删）：列表不再显示，数据仍在库里可恢复。
 * 删的正好是默认模型时，后端会退化成"第一个启用的 chat 模型"，不会让聊天不可用。
 */
async function remove(row: ModelView) {
  try {
    await ElMessageBox.confirm(
      `删除「${row.name}」？这是软删除：列表里不再显示，数据仍留在库里可恢复。`,
      '删除模型',
      { confirmButtonText: '删除', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await deleteModel(row.id)
    ElMessage.success('已删除（软删除）')
    if (editingId.value === row.id) {
      resetForm()
    }
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  }
}

/** 手工标记：给"探测判不准但我知道它支持"的情况留一个出口；清空 = 回到未检测。 */
async function markVision(row: ModelView, value: string) {
  try {
    await markModelVision(row.id, value)
    ElMessage.success(value ? '已标记' : '已清除标记，下次打开聊天页会重新检测')
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  }
}

const form = reactive<ModelRequest & { apiKey: string }>({
  name: '主模型',
  purpose: 'chat',
  baseUrl: '',
  model: '',
  apiKey: '',
  temperature: 0.3,
  maxTokens: 0,
  isDefault: true,
  isFallback: false,
  enabled: true,
})

async function load() {
  loading.value = true
  try {
    models.value = await listModels()
    const current = models.value.find((row) => row.isDefault) ?? models.value[0]
    if (current) {
      applyEdit(current)
    }
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  } finally {
    loading.value = false
  }
}

function applyEdit(row: ModelView) {
  editingId.value = row.id
  form.name = row.name
  form.purpose = row.purpose
  form.baseUrl = row.baseUrl
  form.model = row.model
  form.apiKey = ''
  form.temperature = row.temperature ?? 0.3
  form.maxTokens = row.maxTokens ?? 0
  form.isDefault = row.isDefault
  form.isFallback = row.isFallback
  form.enabled = row.enabled
}

function resetForm() {
  editingId.value = ''
  form.name = '主模型'
  form.purpose = 'chat'
  form.baseUrl = ''
  form.model = ''
  form.apiKey = ''
  form.temperature = 0.3
  form.maxTokens = 0
  form.isDefault = true
  form.isFallback = false
  form.enabled = true
}

async function save() {
  if (!form.name || !form.baseUrl || !form.model) {
    ElMessage.warning('name / baseUrl / model 都是必填')
    return
  }
  if (!editingId.value && !form.apiKey) {
    ElMessage.warning('新建配置需要填 API Key（本地模型可留空，但要显式填一个占位值）')
    return
  }
  saving.value = true
  try {
    const payload: ModelRequest = {
      ...form,
      // 空串 = 不改动已存密钥（后端语义），编辑时不要覆盖掉旧 key
      apiKey: form.apiKey || undefined,
    }
    if (editingId.value) {
      await updateModel(editingId.value, payload)
      ElMessage.success('已保存')
    } else {
      await createModel(payload)
      ElMessage.success('已创建')
    }
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  } finally {
    saving.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="settings">
    <header class="settings__head">
      <h2>模型配置</h2>
      <p>
        只支持 OpenAI 兼容协议：填 baseUrl / apiKey / model 三项即可。密钥加密存储，接口只回脱敏值。
        「图片能力」点「检测」会用这个模型自己的端点发一次小请求判定；换模型或换 baseUrl 后会自动作废旧结论。
      </p>
    </header>

    <el-table :data="models" v-loading="loading" size="small" class="settings__table">
      <el-table-column prop="name" label="名称" width="120" />
      <el-table-column prop="baseUrl" label="baseUrl" min-width="200" show-overflow-tooltip />
      <el-table-column prop="model" label="model" width="160" />
      <el-table-column prop="apiKeyMasked" label="API Key" width="140">
        <template #default="{ row }">
          <code>{{ row.apiKeyMasked || '（需重填）' }}</code>
        </template>
      </el-table-column>
      <el-table-column label="默认" width="70">
        <template #default="{ row }">
          <el-tag v-if="row.isDefault" type="success" size="small" effect="light">默认</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="启用" width="70">
        <template #default="{ row }">
          <el-tag :type="row.enabled ? 'success' : 'info'" size="small" effect="plain">
            {{ row.enabled ? '是' : '否' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="图片能力" width="180">
        <template #default="{ row }">
          <template v-if="row.purpose === 'chat'">
            <el-select
              :model-value="row.visionState || ''"
              size="small"
              class="settings__vision"
              @change="(value: string) => markVision(row, value)"
            >
              <el-option
                v-for="option in VISION_OPTIONS"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
            <el-tag
              v-if="row.visionState"
              :type="VISION_TAG[row.visionState] || 'info'"
              size="small"
              effect="plain"
            >
              {{ VISION_TEXT[row.visionState] || row.visionState }}
            </el-tag>
          </template>
          <span v-else class="settings__muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="210">
        <template #default="{ row }">
          <el-button text size="small" type="primary" @click="applyEdit(row)">编辑</el-button>
          <el-button
            v-if="row.purpose === 'chat'"
            text
            size="small"
            :loading="probing === row.id"
            @click="probe(row)"
          >
            检测
          </el-button>
          <el-button text size="small" type="danger" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-card shadow="never" class="settings__form">
      <template #header>
        <div class="settings__form-head">
          <span>{{ editingId ? '编辑配置' : '新增配置' }}</span>
          <el-button v-if="editingId" text size="small" @click="resetForm">改为新增</el-button>
        </div>
      </template>

      <el-form label-position="top">
        <div class="settings__row">
          <el-form-item label="名称" class="settings__col">
            <el-input v-model="form.name" maxlength="64" />
          </el-form-item>
          <el-form-item label="用途" class="settings__col">
            <el-select v-model="form.purpose">
              <el-option label="chat（主循环）" value="chat" />
              <el-option label="utility（压缩/摘要）" value="utility" />
              <el-option label="embedding（知识库向量化）" value="embedding" />
            </el-select>
          </el-form-item>
        </div>

        <el-form-item label="baseUrl（OpenAI 兼容端点）">
          <el-input v-model="form.baseUrl" placeholder="https://api.deepseek.com/v1" />
        </el-form-item>

        <div class="settings__row">
          <el-form-item label="model" class="settings__col">
            <el-input v-model="form.model" placeholder="deepseek-v4-flash" />
          </el-form-item>
          <el-form-item label="API Key（编辑时留空表示不修改）" class="settings__col">
            <el-input v-model="form.apiKey" type="password" show-password placeholder="sk-..." />
          </el-form-item>
        </div>

        <el-alert
          v-if="form.purpose === 'embedding'"
          type="info"
          :closable="false"
          show-icon
          class="settings__hint"
          title="embedding 只需 baseUrl / model / API Key；向量维度由 AIDA_KB_DIM 统一控制（默认 1024），必须与模型实际输出一致。"
        />

        <div v-if="form.purpose !== 'embedding'" class="settings__row">
          <el-form-item label="temperature" class="settings__col">
            <el-input-number v-model="form.temperature" :min="0" :max="2" :step="0.1" />
          </el-form-item>
          <el-form-item label="maxTokens（0 = 用网关默认）" class="settings__col">
            <el-input-number v-model="form.maxTokens" :min="0" :max="200000" :step="1024" />
          </el-form-item>
        </div>

        <div class="settings__row settings__row--switches">
          <el-checkbox v-if="form.purpose !== 'embedding'" v-model="form.isDefault">设为默认（run 使用它）</el-checkbox>
          <el-checkbox v-if="form.purpose !== 'embedding'" v-model="form.isFallback">作为兜底模型</el-checkbox>
          <el-checkbox v-model="form.enabled">启用</el-checkbox>
        </div>

        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </el-form>
    </el-card>
  </div>
</template>

<style scoped>
.settings {
  max-width: 920px;
  margin: 0 auto;
  padding: 24px 20px 60px;
}

.settings__head h2 {
  margin: 0 0 6px;
  font-size: 18px;
}

.settings__head p {
  margin: 0 0 18px;
  font-size: 13px;
  color: #6b7280;
}

.settings__table {
  margin-bottom: 20px;
}

.settings__form-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.settings__row {
  display: flex;
  gap: 16px;
}

.settings__hint {
  margin: 4px 0 12px;
}

.settings__col {
  flex: 1;
  min-width: 0;
}

.settings__row--switches {
  gap: 24px;
  margin-bottom: 16px;
}

code {
  font-family: 'Cascadia Mono', Consolas, monospace;
  font-size: 12px;
}

.settings__vision {
  width: 110px;
  margin-right: 6px;
}

.settings__muted {
  color: #9ca3af;
}
</style>
