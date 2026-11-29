<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  getChannelStatus,
  listChannelAccounts,
  listChannelMessages,
  registerChannelAccount, removeChannelAccount,
  setChannelPermission, setChannelPin,
  type ChannelAccount,
  type ChannelMessage,
  type ChannelStatus,
} from '@/api/channel'

const status = ref<ChannelStatus | null>(null)
const accounts = ref<ChannelAccount[]>([])
const messages = ref<ChannelMessage[]>([])
const loading = ref(false)
const saving = ref(false)

const form = ref({ channel: 'WECHAT', externalId: '', displayName: '' })
const pinDialog = ref<{ visible: boolean; account: ChannelAccount | null; pin: string }>({
  visible: false,
  account: null,
  pin: '',
})

const gatewayTone = computed(() => {
  const value = status.value?.gatewayStatus
  if (value === 'UP') return 'success'
  if (value === 'DISABLED') return 'info'
  return 'warning'
})

const gatewayText = computed(() => {
  const value = status.value?.gatewayStatus
  if (value === 'UP') return 'OpenClaw 已连接'
  if (value === 'DISABLED') return '远程入口未启用'
  return 'OpenClaw 未连接（可降级：Web 端不受影响）'
})

async function load() {
  loading.value = true
  try {
    const [s, a, m] = await Promise.all([
      getChannelStatus(),
      listChannelAccounts(),
      listChannelMessages(undefined, 50),
    ])
    status.value = s
    accounts.value = a
    messages.value = m
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '加载失败')
  } finally {
    loading.value = false
  }
}

async function submitAccount() {
  if (!form.value.externalId.trim()) {
    ElMessage.warning('请填写 wxid / QQ openid')
    return
  }
  saving.value = true
  try {
    await registerChannelAccount({
      channel: form.value.channel,
      externalId: form.value.externalId.trim(),
      displayName: form.value.displayName.trim(),
    })
    ElMessage.success('已加入白名单')
    form.value = { channel: form.value.channel, externalId: '', displayName: '' }
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '保存失败')
  } finally {
    saving.value = false
  }
}

async function removeAccount(account: ChannelAccount) {
  try {
    await ElMessageBox.confirm(
      `移除后，来自 ${account.externalId} 的消息会被直接丢弃，确定？`,
      '移除白名单',
      { type: 'warning', confirmButtonText: '移除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await removeChannelAccount(account.id)
    ElMessage.success('已移除')
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '移除失败')
  }
}

async function changeMode(account: ChannelAccount, mode: string) {
  const label = mode === 'TRUSTED' ? '免审批' : mode === 'READONLY' ? '只读' : '严格'
  if (mode === 'TRUSTED') {
    try {
      await ElMessageBox.confirm(
        `开启后，来自 ${account.externalId} 的高危操作将不再询问口令，直接执行并写入审计。确定？`,
        '开启免审批',
        { type: 'warning', confirmButtonText: '开启', cancelButtonText: '取消' },
      )
    } catch {
      return
    }
  }
  try {
    await setChannelPermission(account.id, mode)
    ElMessage.success(`已切换为${label}`)
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '切换失败')
  }
}

function openPin(account: ChannelAccount) {
  pinDialog.value = { visible: true, account, pin: '' }
}

async function submitPin() {
  const account = pinDialog.value.account
  if (!account) return
  if (!/^\d{6}$/.test(pinDialog.value.pin)) {
    ElMessage.warning('PIN 必须是 6 位数字')
    return
  }
  try {
    await setChannelPin(account.id, pinDialog.value.pin)
    ElMessage.success('PIN 已更新')
    pinDialog.value.visible = false
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '设置失败')
  }
}

function statusTag(value: string) {
  if (value === 'DONE') return 'success'
  if (value === 'FAILED' || value === 'DROPPED') return 'danger'
  if (value === 'PROCESSING') return 'warning'
  return 'info'
}

onMounted(load)
</script>

<template>
  <div class="channel">
    <header class="channel__head">
      <h2>渠道</h2>
      <el-button text :loading="loading" @click="load">刷新</el-button>
    </header>

    <el-card shadow="never" class="channel__card">
      <div class="channel__status">
        <div>
          <div class="channel__label">远程入口</div>
          <el-tag :type="status?.enabled ? 'success' : 'info'" effect="light">
            {{ status?.enabled ? '已启用' : '未启用' }}
          </el-tag>
        </div>
        <div>
          <div class="channel__label">OpenClaw Gateway</div>
          <el-tag :type="gatewayTone" effect="light">{{ gatewayText }}</el-tag>
          <div class="channel__hint">{{ status?.gatewayUrl }}</div>
        </div>
        <div>
          <div class="channel__label">限频 / 分段</div>
          <div class="channel__value">
            {{ status?.rateLimitPerMinute ?? '-' }} 条/分钟 · {{ status?.chunkSize ?? '-' }} 字/段
          </div>
        </div>
      </div>
    </el-card>

    <el-card shadow="never" class="channel__card">
      <template #header>白名单（只显示当前账号绑定的 wxid / QQ openid）</template>
      <div class="channel__form">
        <el-select v-model="form.channel" style="width: 120px">
          <el-option label="微信" value="WECHAT" />
          <el-option label="QQ" value="QQ" />
        </el-select>
        <el-input v-model="form.externalId" placeholder="wxid 或 QQ openid" style="width: 320px" />
        <el-input v-model="form.displayName" placeholder="备注（可选）" style="width: 160px" />
        <el-button type="primary" :loading="saving" @click="submitAccount">加入白名单</el-button>
      </div>
      <el-table :data="accounts" size="small" empty-text="还没有白名单记录">
        <el-table-column prop="channel" label="渠道" width="100" />
        <el-table-column prop="externalId" label="外部 ID" min-width="260" />
        <el-table-column prop="displayName" label="备注" width="140" />
        <el-table-column label="审批 PIN" width="120">
          <template #default="{ row }">
            <el-tag :type="row.pinSet ? 'success' : 'warning'" effect="plain" size="small">
              {{ row.pinSet ? '已设置' : '未设置' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="通道权限" width="190">
          <template #default="{ row }">
            <el-select
              :model-value="row.permissionMode"
              size="small"
              @change="(mode: string) => changeMode(row, mode)"
            >
              <el-option label="严格（每次口令）" value="STRICT" />
              <el-option label="免审批（自动批准）" value="TRUSTED" />
              <el-option label="只读（拒绝改动）" value="READONLY" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="180">
          <template #default="{ row }">
            <el-button text size="small" @click="openPin(row)">设置 PIN</el-button>
            <el-button text type="danger" size="small" @click="removeAccount(row)">移除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card shadow="never" class="channel__card">
      <template #header>最近消息</template>
      <el-table :data="messages" size="small" empty-text="还没有远程消息">
        <el-table-column prop="createdAt" label="时间" width="180" />
        <el-table-column prop="channel" label="渠道" width="90" />
        <el-table-column prop="peerId" label="会话方" min-width="220" />
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="statusTag(row.status)" effect="light" size="small">{{ row.status }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="preview" label="内容" min-width="320" />
      </el-table>
    </el-card>

    <el-dialog v-model="pinDialog.visible" title="设置审批 PIN" width="360px">
      <p class="channel__hint">
        远程执行 CONFIRM 级操作时需要输入这 6 位数字；连续错 3 次会锁定并取消该操作。
      </p>
      <el-input
        v-model="pinDialog.pin"
        maxlength="6"
        show-password
        placeholder="6 位数字"
        @keyup.enter="submitPin"
      />
      <template #footer>
        <el-button @click="pinDialog.visible = false">取消</el-button>
        <el-button type="primary" @click="submitPin">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.channel {
  display: flex;
  flex-direction: column;
  gap: 16px;
  padding: 20px 24px 40px;
  /* 与知识库/记忆/账号页一致：主内容区是 overflow:hidden（聊天页自管滚动），
     每个页面要自己滚。少了这两行，白名单一长就被裁在窗口外、连滚动条都没有。 */
  height: 100%;
  overflow: auto;
}

.channel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.channel > * {
  /* flex 容器会把卡片压扁去适配高度：压扁后表格被裁在卡片里，外层反而“没有可滚内容”。
     固定住卡片高度，让内容把 scrollHeight 撑起来，overflow:auto 才有意义。 */
  flex: 0 0 auto;
}

.channel__card {
  border-radius: 10px;
}

.channel__status {
  display: flex;
  gap: 48px;
  flex-wrap: wrap;
}

.channel__label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 6px;
}

.channel__value {
  font-size: 14px;
}

.channel__hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-top: 4px;
}

.channel__form {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
</style>
