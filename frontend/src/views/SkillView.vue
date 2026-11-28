<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createSkill,
  getSkill,
  listSkills,
  removeSkill,
  setSkillEnabled,
  updateSkill,
  type SkillFile,
  type SkillView,
} from '@/api/skill'

/**
 * 技能页（M5-P2 续）。
 *
 * "上传"做成三件事：拖/选一个 .md 读进正文、粘贴文本、或手写。
 * 脚本用"路径 + 内容"两列维护——技能里的脚本要靠 bash 真执行，
 * 所以必须能以文件形式落到 agent 的数据目录（落盘由 agent 在 load_skill 时完成）。
 */

const skills = ref<SkillView[]>([])
const loading = ref(false)
const saving = ref(false)
const fileInput = ref<HTMLInputElement | null>(null)

const dialog = reactive({
  visible: false,
  id: '',
  name: '',
  description: '',
  content: '',
  files: [] as SkillFile[],
  enabled: true,
})

const isEdit = computed(() => !!dialog.id)

async function load() {
  loading.value = true
  try {
    skills.value = await listSkills()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '加载失败')
  } finally {
    loading.value = false
  }
}

function openCreate() {
  dialog.id = ''
  dialog.name = ''
  dialog.description = ''
  dialog.content = ''
  dialog.files = []
  dialog.enabled = true
  dialog.visible = true
}

async function openEdit(skill: SkillView) {
  try {
    const full = await getSkill(skill.id)
    dialog.id = skill.id
    dialog.name = full.name
    dialog.description = full.description
    dialog.content = full.content
    dialog.files = full.files || []
    dialog.enabled = skill.enabled
    dialog.visible = true
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '读取失败')
  }
}

/** 从本地 .md 读入正文；有 frontmatter 就顺手填名字与描述。 */
async function pickFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  const text = await file.text()
  const match = /^---\r?\n([\s\S]*?)\r?\n---\r?\n?/.exec(text)
  if (match) {
    const meta: Record<string, string> = {}
    for (const line of match[1].split(/\r?\n/)) {
      const index = line.indexOf(':')
      if (index > 0) meta[line.slice(0, index).trim().toLowerCase()] = line.slice(index + 1).trim()
    }
    dialog.name = meta.name || file.name.replace(/\.md$/i, '')
    dialog.description = meta.description || dialog.description
    dialog.content = text.slice(match[0].length)
  } else {
    dialog.name = dialog.name || file.name.replace(/\.md$/i, '')
    dialog.content = text
  }
  if (fileInput.value) fileInput.value.value = ''
}

function addFile() {
  dialog.files.push({ path: '', content: '' })
}

function removeFile(index: number) {
  dialog.files.splice(index, 1)
}

async function submit() {
  if (!dialog.name.trim()) {
    ElMessage.warning('请填写技能名')
    return
  }
  if (!dialog.content.trim()) {
    ElMessage.warning('请填写技能正文')
    return
  }
  const files = dialog.files.filter((item) => item.path.trim())
  saving.value = true
  try {
    if (isEdit.value) {
      await updateSkill(dialog.id, {
        description: dialog.description,
        content: dialog.content,
        files,
        enabled: dialog.enabled,
      })
      ElMessage.success('已保存（版本 +1，agent 会重写落盘文件）')
    } else {
      await createSkill({
        name: dialog.name.trim(),
        description: dialog.description,
        content: dialog.content,
        files,
      })
      ElMessage.success('已上传')
    }
    dialog.visible = false
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '保存失败')
  } finally {
    saving.value = false
  }
}

async function toggle(skill: SkillView, enabled: boolean) {
  try {
    await setSkillEnabled(skill.id, enabled)
    skill.enabled = enabled
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '切换失败')
    await load()
  }
}

async function remove(skill: SkillView) {
  try {
    await ElMessageBox.confirm(
      `删除后「${skill.name}」不再出现在技能目录里（软删，可恢复）。确定？`,
      '删除技能',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await removeSkill(skill.id)
    ElMessage.success('已删除')
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '删除失败')
  }
}

onMounted(load)
</script>

<template>
  <div class="skill">
    <header class="skill__head">
      <div>
        <h2>技能</h2>
        <p class="skill__hint">
          技能是"操作手册"：目录常驻系统提示，正文在模型调用 <b>load_skill</b> 时加载；
          脚本会落到 agent 的数据目录，供 bash 执行（仍走权限判定）。
        </p>
      </div>
      <div class="skill__actions">
        <el-button text :loading="loading" @click="load">刷新</el-button>
        <el-button type="primary" @click="openCreate">上传技能</el-button>
      </div>
    </header>

    <el-card shadow="never">
      <el-table :data="skills" size="small" empty-text="还没有技能">
        <el-table-column label="名称" width="200">
          <template #default="{ row }">
            <div class="skill__name">{{ row.name }}</div>
            <div class="skill__meta">v{{ row.version }} · {{ row.source === 'SEED' ? '示例' : '上传' }}</div>
          </template>
        </el-table-column>
        <el-table-column prop="description" label="描述" min-width="260" />
        <el-table-column label="脚本" width="200">
          <template #default="{ row }">
            <span v-if="!row.files?.length" class="skill__meta">—</span>
            <el-tag v-for="file in row.files" :key="file" size="small" effect="plain" class="skill__file">
              {{ file }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="正文" min-width="240">
          <template #default="{ row }">
            <span class="skill__preview">{{ row.contentPreview || '（空）' }}</span>
            <span class="skill__meta"> · {{ row.contentLength }} 字</span>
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
        <el-table-column label="操作" width="150">
          <template #default="{ row }">
            <el-button text size="small" @click="openEdit(row)">编辑</el-button>
            <el-button text type="danger" size="small" @click="remove(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog
      v-model="dialog.visible"
      :title="isEdit ? '编辑技能' : '上传技能'"
      width="720px"
      top="6vh"
    >
      <el-form label-width="80px">
        <el-form-item label="技能名">
          <el-input
            v-model="dialog.name"
            :disabled="isEdit"
            placeholder="小写字母/数字/连字符，会成为工具里的技能名"
            style="width: 260px"
          />
          <input
            ref="fileInput"
            type="file"
            accept=".md,.markdown,.txt"
            style="display: none"
            @change="pickFile"
          />
          <el-button size="small" style="margin-left: 8px" @click="fileInput?.click()">
            从 .md 文件读取
          </el-button>
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="dialog.description" placeholder="一句话：什么时候该用这个技能" />
        </el-form-item>
        <el-form-item label="正文">
          <el-input
            v-model="dialog.content"
            type="textarea"
            :rows="12"
            class="skill__mono"
            placeholder="技能正文（Markdown）。写清步骤、判断条件、失败怎么处理。"
          />
        </el-form-item>
        <el-form-item label="脚本">
          <div class="skill__files">
            <div v-for="(file, index) in dialog.files" :key="index" class="skill__file-row">
              <el-input v-model="file.path" size="small" placeholder="run.cmd / scripts/build.py" />
              <el-input
                v-model="file.content"
                size="small"
                type="textarea"
                :rows="2"
                class="skill__mono"
                placeholder="脚本内容（纯文本；执行时仍要过权限判定）"
              />
              <el-button text type="danger" size="small" @click="removeFile(index)">移除</el-button>
            </div>
            <el-button text size="small" type="primary" @click="addFile">添加脚本</el-button>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.skill {
  display: flex;
  flex-direction: column;
  gap: 16px;
  padding: 20px;
}

.skill__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}

.skill__head h2 {
  margin: 0 0 6px;
}

.skill__hint {
  margin: 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  max-width: 720px;
}

.skill__actions {
  display: flex;
  gap: 8px;
}

.skill__name {
  font-weight: 600;
}

.skill__meta {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.skill__preview {
  font-size: 12px;
  color: var(--el-text-color-regular);
}

.skill__file {
  margin: 0 4px 4px 0;
}

.skill__files {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
}

.skill__file-row {
  display: grid;
  grid-template-columns: 200px 1fr 60px;
  gap: 8px;
  align-items: start;
}

.skill__mono :deep(textarea) {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
}
</style>
