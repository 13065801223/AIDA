<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createUser,
  getPermissionMatrix,
  listUsers,
  removeUser,
  resetPassword,
  updateUser,
  type PermissionMatrix,
  type UserView,
} from '@/api/user'
import { useAuthStore } from '@/auth/store'

/**
 * 账号管理页（M5-P3，仅 server 多用户模式）。
 *
 * 桌面版单用户不显示入口：身份来自配置文件，建账号没有登录入口，
 * 显示了只会让人以为坏了（对应后端 10007 MULTI_USER_DISABLED）。
 */

const auth = useAuthStore()
const users = ref<UserView[]>([])
const matrix = ref<PermissionMatrix | null>(null)
const loading = ref(false)
const saving = ref(false)

const dialog = reactive({
  visible: false,
  username: '',
  displayName: '',
  password: '',
  role: 'USER',
})

const passwordDialog = reactive({ visible: false, id: '', username: '', password: '' })

const roleLabel = (role: string) => (role === 'ADMIN' ? '管理员' : '普通用户')

async function load() {
  loading.value = true
  try {
    users.value = await listUsers()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '加载失败')
  } finally {
    loading.value = false
  }
}

async function loadMatrix() {
  try {
    matrix.value = await getPermissionMatrix()
  } catch {
    matrix.value = null
  }
}

function openCreate() {
  dialog.username = ''
  dialog.displayName = ''
  dialog.password = ''
  dialog.role = 'USER'
  dialog.visible = true
}

async function submit() {
  if (!dialog.username.trim() || !dialog.password) {
    ElMessage.warning('用户名与密码都必填')
    return
  }
  saving.value = true
  try {
    await createUser({
      username: dialog.username.trim(),
      password: dialog.password,
      displayName: dialog.displayName.trim() || undefined,
      role: dialog.role,
    })
    dialog.visible = false
    ElMessage.success('账号已创建')
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '创建失败')
  } finally {
    saving.value = false
  }
}

async function changeRole(row: UserView, role: string) {
  try {
    await updateUser(row.id, { role })
    ElMessage.success('角色已更新（该用户下一次请求即生效）')
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '更新失败')
    await load()
  }
}

async function toggleStatus(row: UserView) {
  const next = row.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'
  try {
    await updateUser(row.id, { status: next })
    ElMessage.success(next === 'ACTIVE' ? '已启用' : '已停用')
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '更新失败')
  }
}

function openPassword(row: UserView) {
  passwordDialog.id = row.id
  passwordDialog.username = row.username
  passwordDialog.password = ''
  passwordDialog.visible = true
}

async function submitPassword() {
  if (passwordDialog.password.length < 8) {
    ElMessage.warning('密码至少 8 位')
    return
  }
  try {
    await resetPassword(passwordDialog.id, passwordDialog.password)
    passwordDialog.visible = false
    ElMessage.success('密码已重置')
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '重置失败')
  }
}

async function drop(row: UserView) {
  try {
    await ElMessageBox.confirm(
      `删除账号 ${row.username}？（软删，历史数据保留）`,
      '删除账号',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await removeUser(row.id)
    ElMessage.success('已删除')
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '删除失败')
  }
}

onMounted(async () => {
  await Promise.all([load(), loadMatrix()])
})
</script>

<template>
  <section class="users">
    <header class="users__head">
      <div>
        <h2>账号与权限</h2>
        <p class="users__hint">
          角色决定权限点；权限点决定能调哪些接口。改角色后该用户下一次请求生效（不用重新登录）。
        </p>
      </div>
      <el-button type="primary" @click="openCreate">新增账号</el-button>
    </header>

    <el-table v-loading="loading" :data="users" size="small" border>
      <el-table-column prop="username" label="用户名" width="160" />
      <el-table-column prop="displayName" label="显示名" width="160" />
      <el-table-column label="角色" width="150">
        <template #default="{ row }">
          <el-select
            :model-value="row.role"
            size="small"
            :disabled="row.id === auth.userId"
            @change="(value: string) => changeRole(row, value)"
          >
            <el-option label="管理员" value="ADMIN" />
            <el-option label="普通用户" value="USER" />
          </el-select>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'ACTIVE' ? 'success' : 'info'" size="small" effect="plain">
            {{ row.status === 'ACTIVE' ? '启用' : '停用' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="最近登录" width="170">
        <template #default="{ row }">{{ row.lastLoginAt?.replace('T', ' ').slice(0, 19) || '—' }}</template>
      </el-table-column>
      <el-table-column label="操作" min-width="220">
        <template #default="{ row }">
          <el-button link size="small" @click="openPassword(row)">重置密码</el-button>
          <el-button link size="small" :disabled="row.id === auth.userId" @click="toggleStatus(row)">
            {{ row.status === 'ACTIVE' ? '停用' : '启用' }}
          </el-button>
          <el-button link type="danger" size="small" :disabled="row.id === auth.userId" @click="drop(row)">
            删除
          </el-button>
        </template>
      </el-table-column>
    </el-table>

    <h3 class="users__section">角色权限矩阵</h3>
    <p class="users__hint">灰色表示该角色没有这个权限点；接口层用同一个 code 判定。</p>
    <el-table v-if="matrix" :data="matrix.permissions" size="small" border max-height="360">
      <el-table-column prop="module" label="模块" width="120" />
      <el-table-column prop="code" label="权限点" width="200" />
      <el-table-column prop="name" label="说明" min-width="220" />
      <el-table-column v-for="(codes, role) in matrix.roles" :key="role" :label="roleLabel(String(role))" width="120">
        <template #default="{ row }">
          <el-tag v-if="codes.includes(row.code)" type="success" size="small" effect="plain">有</el-tag>
          <span v-else class="users__none">—</span>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialog.visible" title="新增账号" width="440px">
      <el-form label-width="88px">
        <el-form-item label="用户名">
          <el-input v-model="dialog.username" placeholder="3–64 位字母数字 ._-" />
        </el-form-item>
        <el-form-item label="显示名">
          <el-input v-model="dialog.displayName" placeholder="可选" />
        </el-form-item>
        <el-form-item label="密码">
          <el-input v-model="dialog.password" type="password" show-password placeholder="至少 8 位" />
        </el-form-item>
        <el-form-item label="角色">
          <el-select v-model="dialog.role" style="width: 100%">
            <el-option label="普通用户" value="USER" />
            <el-option label="管理员" value="ADMIN" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">创建</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="passwordDialog.visible" :title="`重置密码 · ${passwordDialog.username}`" width="420px">
      <el-input v-model="passwordDialog.password" type="password" show-password placeholder="新密码（至少 8 位）" />
      <template #footer>
        <el-button @click="passwordDialog.visible = false">取消</el-button>
        <el-button type="primary" @click="submitPassword">确认重置</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.users {
  padding: 20px 24px 40px;
  overflow: auto;
  height: 100%;
}

.users__head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 16px;
}

.users__head h2 {
  margin: 0 0 4px;
  font-size: 18px;
}

.users__hint {
  margin: 0 0 12px;
  color: #6b7280;
  font-size: 12px;
}

.users__section {
  margin: 28px 0 6px;
  font-size: 14px;
}

.users__none {
  color: #d1d5db;
}
</style>
