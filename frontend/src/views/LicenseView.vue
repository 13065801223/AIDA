<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  activateLicense,
  deactivateLicense,
  getLicense,
  REASON_LABELS,
  type LicenseStatus,
} from '@/api/license'

/**
 * 授权页（M5-P6）。
 *
 * 三件事：看状态、复制硬件指纹（发给发行方换授权码）、粘贴授权码激活。
 * 未激活时后端进入只读模式，页面要把"为什么不能写"说清楚，
 * 而不是让用户以为程序坏了。
 */
const status = ref<LicenseStatus | null>(null)
const loading = ref(false)
const activating = ref(false)
const code = ref('')

const tagType = computed(() => {
  if (!status.value) return 'info'
  if (!status.value.enabled) return 'info'
  return status.value.licensed ? 'success' : 'warning'
})

const headline = computed(() => {
  if (!status.value) return '读取中…'
  if (!status.value.enabled) return '授权模块未启用（个人版，不限制功能）'
  return status.value.licensed ? `已授权给 ${status.value.licensee || '本机'}` : REASON_LABELS[status.value.reason]
})

async function refresh() {
  loading.value = true
  try {
    status.value = await getLicense()
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  } finally {
    loading.value = false
  }
}

async function copyFingerprint() {
  const fingerprint = status.value?.fingerprint ?? ''
  if (!fingerprint) return
  try {
    await navigator.clipboard.writeText(fingerprint)
    ElMessage.success('指纹已复制，发给发行方换取授权码')
  } catch {
    ElMessage.warning('浏览器不允许写剪贴板，请手动选中复制')
  }
}

async function activate() {
  if (!code.value.trim()) {
    ElMessage.warning('请先粘贴授权码')
    return
  }
  activating.value = true
  try {
    status.value = await activateLicense(code.value.trim())
    ElMessage.success('激活成功')
    code.value = ''
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  } finally {
    activating.value = false
  }
}

async function deactivate() {
  try {
    await ElMessageBox.confirm('移除后本机回到未激活状态（只读）。确定继续？', '移除授权', {
      type: 'warning',
      confirmButtonText: '移除',
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  try {
    status.value = await deactivateLicense()
    ElMessage.success('已移除授权')
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : String(error))
  }
}

onMounted(refresh)
</script>

<template>
  <section class="license" v-loading="loading">
    <header class="license__head">
      <div>
        <h2>授权</h2>
        <p class="license__hint">授权与这台机器的硬件指纹绑定；换机需要重新签发。</p>
      </div>
      <el-tag :type="tagType" effect="light" round>{{ headline }}</el-tag>
    </header>

    <el-card shadow="never" class="license__card">
      <dl class="license__grid">
        <dt>硬件指纹</dt>
        <dd>
          <code class="license__fingerprint">{{ status?.fingerprint || '-' }}</code>
          <el-button text type="primary" size="small" @click="copyFingerprint">复制</el-button>
        </dd>
        <dt>被授权方</dt>
        <dd>{{ status?.licensee || '—' }}</dd>
        <dt>到期时间</dt>
        <dd>{{ status?.expiresAt || '—' }}</dd>
        <dt>功能位</dt>
        <dd>{{ status?.features?.length ? status.features.join(' / ') : '—' }}</dd>
        <dt>只读模式</dt>
        <dd>{{ status?.readOnly ? '是（未授权，写入被拒绝）' : '否' }}</dd>
      </dl>
    </el-card>

    <el-card v-if="status?.enabled" shadow="never" class="license__card">
      <template #header>激活</template>
      <el-input
        v-model="code"
        type="textarea"
        :rows="4"
        placeholder="粘贴 AIDA1.xxxx.yyyy 格式的授权码"
      />
      <div class="license__actions">
        <el-button type="primary" :loading="activating" @click="activate">激活</el-button>
        <el-button v-if="status?.licensed" @click="deactivate">移除本机授权</el-button>
      </div>
    </el-card>
  </section>
</template>

<style scoped>
.license {
  padding: 20px 24px;
  max-width: 880px;
}

.license__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 12px;
}

.license__head h2 {
  margin: 0 0 4px;
  font-size: 18px;
}

.license__hint {
  margin: 0;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}

.license__card {
  margin-bottom: 16px;
}

.license__grid {
  display: grid;
  grid-template-columns: 96px 1fr;
  gap: 10px 16px;
  margin: 0;
  font-size: 14px;
}

.license__grid dt {
  color: var(--el-text-color-secondary);
}

.license__grid dd {
  margin: 0;
  word-break: break-all;
}

.license__fingerprint {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  background: var(--el-fill-color-light);
  padding: 2px 6px;
  border-radius: 4px;
}

.license__actions {
  display: flex;
  gap: 8px;
  margin-top: 12px;
}
</style>
