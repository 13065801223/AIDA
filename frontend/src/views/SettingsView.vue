<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { createModel, listModels, updateModel, type ModelRequest, type ModelView } from '@/run/api'

const models = ref<ModelView[]>([])
const loading = ref(false)
const saving = ref(false)
const editingId = ref('')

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
      <p>只支持 OpenAI 兼容协议：填 baseUrl / apiKey / model 三项即可。密钥加密存储，接口只回脱敏值。</p>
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
      <el-table-column label="操作" width="90">
        <template #default="{ row }">
          <el-button text size="small" type="primary" @click="applyEdit(row)">编辑</el-button>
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

        <div class="settings__row">
          <el-form-item label="temperature" class="settings__col">
            <el-input-number v-model="form.temperature" :min="0" :max="2" :step="0.1" />
          </el-form-item>
          <el-form-item label="maxTokens（0 = 用网关默认）" class="settings__col">
            <el-input-number v-model="form.maxTokens" :min="0" :max="200000" :step="1024" />
          </el-form-item>
        </div>

        <div class="settings__row settings__row--switches">
          <el-checkbox v-model="form.isDefault">设为默认（run 使用它）</el-checkbox>
          <el-checkbox v-model="form.isFallback">作为兜底模型</el-checkbox>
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
</style>
