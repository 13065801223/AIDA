<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  configureOpenClaw,
  getChannelStatus,
  getOpenClawStatus,
  listChannelAccounts,
  listChannelMessages,
  registerChannelAccount, removeChannelAccount,
  setChannelPermission, setChannelPin,
  startOpenClaw,
  type ChannelAccount,
  type ChannelMessage,
  type ChannelStatus,
  type OpenClawStatus,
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

const guide = ref<{
  visible: boolean
  stateDir: string
  wechatPeer: string
  qqPeer: string
  status: OpenClawStatus | null
  busy: boolean
}>({ visible: false, stateDir: '', wechatPeer: '', qqPeer: '', status: null, busy: false })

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

// ---------------------------------------------------------------- OpenClaw 接入

async function openGuide() {
  guide.value.visible = true
  await refreshGuide()
}

async function refreshGuide() {
  guide.value.busy = true
  try {
    const info = await getOpenClawStatus(guide.value.stateDir || undefined)
    guide.value.status = info
    if (!guide.value.stateDir) guide.value.stateDir = info.stateDir
    if (!guide.value.wechatPeer) guide.value.wechatPeer = info.wechatPeer
    if (!guide.value.qqPeer) guide.value.qqPeer = info.qqPeer
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '探测 OpenClaw 失败')
  } finally {
    guide.value.busy = false
  }
}

async function applyGuide() {
  if (!guide.value.wechatPeer.trim() && !guide.value.qqPeer.trim()) {
    ElMessage.warning('请至少填写一个微信 / QQ 会话方 ID')
    return
  }
  guide.value.busy = true
  try {
    const result = await configureOpenClaw({
      stateDir: guide.value.stateDir,
      wechatPeer: guide.value.wechatPeer,
      qqPeer: guide.value.qqPeer,
    })
    ElMessage.success(`已写入接入配置${result.backupPath ? '（旧配置已备份）' : ''}`)
    await refreshGuide()
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '写入失败')
  } finally {
    guide.value.busy = false
  }
}

async function launchGateway() {
  guide.value.busy = true
  try {
    await startOpenClaw(guide.value.stateDir)
    ElMessage.success('已请求启动 Gateway，约 10 秒后点「刷新状态」')
    await refreshGuide()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '启动失败')
  } finally {
    guide.value.busy = false
  }
}

async function copyText(text: string, label: string) {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`${label}已复制`)
  } catch {
    ElMessage.warning('复制失败，请手动选择文本')
  }
}

async function registerFromMessage(row: ChannelMessage) {
  if (!row.peerId) {
    ElMessage.warning('这条消息没有记录会话方 ID')
    return
  }
  saving.value = true
  try {
    await registerChannelAccount({
      channel: row.channel,
      externalId: row.peerId,
      displayName: '从最近消息登记',
    })
    ElMessage.success('已加入白名单')
    await load()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '登记失败')
  } finally {
    saving.value = false
  }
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
          <el-button text size="small" type="primary" class="channel__guide-btn" @click="openGuide">
            远程访问连接说明
          </el-button>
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
        <el-table-column prop="preview" label="内容" min-width="260" />
        <el-table-column label="操作" width="100">
          <template #default="{ row }">
            <el-button text size="small" type="primary" :loading="saving" @click="registerFromMessage(row)">
              登记白名单
            </el-button>
          </template>
        </el-table-column>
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

    <el-dialog v-model="guide.visible" title="远程访问（OpenClaw）连接说明" width="720px">
      <el-alert type="info" :closable="false" show-icon class="channel__hint"
        title="AIDA 只监听 127.0.0.1，OpenClaw 必须与 AIDA 装在同一台电脑。微信/QQ 扫码登录只能本人完成，AIDA 不代办。" />

      <el-steps :active="status?.gatewayStatus === 'UP' ? 4 : guide.status?.configured ? 3 : 1" simple class="channel__steps">
        <el-step title="安装 / 检测" />
        <el-step title="写入接入配置" />
        <el-step title="启动 Gateway" />
        <el-step title="扫码登录 + 绑定会话" />
      </el-steps>

      <div class="channel__guide-status">
        <div><b>state 目录：</b>{{ guide.status?.stateDir || '-' }}</div>
        <div><b>配置文件：</b>{{ guide.status?.configExists ? '已找到' : '未找到' }}</div>
        <div><b>接入配置：</b>{{ guide.status?.configured ? '已写入 aida-acp.cmd' : '尚未写入' }}</div>
        <div><b>Gateway：</b>{{ guide.status?.gatewayCmdExists ? '启动脚本已找到' : '未找到 run-gateway.cmd' }}</div>
      </div>

      <el-form label-position="top" class="channel__guide-form">
        <el-form-item label="OpenClaw state 目录（默认 ~/.openclaw；你本机可能在 D:\OpenClaw\state）">
          <el-input v-model="guide.stateDir" placeholder="留空自动探测" />
        </el-form-item>
        <div class="channel__guide-row">
          <el-form-item label="微信 peer（可选，已从配置读取）">
            <el-input v-model="guide.wechatPeer" placeholder="o9cq80...@im.wechat" />
          </el-form-item>
          <el-form-item label="QQ peer（可选）">
            <el-input v-model="guide.qqPeer" placeholder="QQ openid" />
          </el-form-item>
        </div>
      </el-form>

      <ol class="channel__guide-steps">
        <li>点「重新检测」；若未安装 OpenClaw，先安装并登录微信 / QQ 插件。</li>
        <li>点「写入接入配置」：自动备份 <code>openclaw.json</code>，把 AIDA 的 ACP 入口写进去。</li>
        <li>点「启动 Gateway」；启动后在微信/QQ 里对助手会话执行绑定命令：</li>
      </ol>
      <div class="channel__guide-copy">
        <code>/acp spawn aida-agent --bind here</code>
        <el-button size="small" @click="copyText('/acp spawn aida-agent --bind here', '微信绑定命令')">复制微信命令</el-button>
        <code>/acp spawn aida-agent-qq --bind here</code>
        <el-button size="small" @click="copyText('/acp spawn aida-agent-qq --bind here', 'QQ绑定命令')">复制 QQ 命令</el-button>
      </div>
      <p class="channel__hint">绑定成功后直接发消息即可。若提示"该账号不在白名单"，在下方「最近消息」里点「登记白名单」。</p>

      <template #footer>
        <el-button :loading="guide.busy" @click="refreshGuide">刷新状态</el-button>
        <el-button :loading="guide.busy" @click="launchGateway">启动 Gateway</el-button>
        <el-button type="primary" :loading="guide.busy" @click="applyGuide">写入接入配置</el-button>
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

.channel__guide-btn {
  margin-top: 2px;
  padding: 0;
  height: auto;
}

.channel__steps {
  margin: 16px 0;
}

.channel__guide-status {
  background: var(--el-fill-color-light);
  border-radius: 8px;
  padding: 10px 14px;
  font-size: 12px;
  line-height: 1.9;
  margin-bottom: 12px;
}

.channel__guide-row {
  display: flex;
  gap: 12px;
}

.channel__guide-row > * {
  flex: 1;
  min-width: 0;
}

.channel__guide-steps {
  font-size: 13px;
  line-height: 1.9;
  padding-left: 20px;
  margin-bottom: 8px;
}

.channel__guide-copy {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.channel__guide-copy code {
  background: var(--el-fill-color-light);
  padding: 4px 8px;
  border-radius: 4px;
  font-size: 12px;
}
</style>
