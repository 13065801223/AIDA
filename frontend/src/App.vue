<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { fetchHealth } from '@/api/system'
import EchoView from '@/views/EchoView.vue'
import { useConfigStore } from '@/stores/config'

const configStore = useConfigStore()

const online = ref(false)
const version = ref('')
let timer: number | undefined

async function checkHealth() {
  try {
    const health = await fetchHealth()
    online.value = health.status === 'UP'
    version.value = health.version
  } catch {
    online.value = false
    version.value = ''
  }
}

onMounted(async () => {
  await checkHealth()
  timer = window.setInterval(checkHealth, 15000)
  if (configStore.source === 'default') {
    ElMessage.warning('public/config.json 加载失败，已使用内置默认配置')
  }
})

onBeforeUnmount(() => {
  if (timer) {
    window.clearInterval(timer)
  }
})
</script>

<template>
  <main class="aida-page">
    <header class="aida-header">
      <div>
        <h1 class="aida-header__title">{{ configStore.appName }} · M0 链路验证</h1>
        <p class="aida-header__subtitle">浏览器 → Spring Boot → Python → SSE 逐字回显</p>
      </div>
      <div class="aida-meta">
        <el-tag :type="online ? 'success' : 'danger'" effect="light" round>
          {{ online ? '后端在线' : '后端离线' }}
        </el-tag>
        <el-tag v-if="version" type="info" effect="plain" round>{{ version }}</el-tag>
      </div>
    </header>

    <EchoView />

    <footer class="aida-footer">
      <div>apiBase：{{ configStore.apiBase || '（空）' }} · 配置来源：{{ configStore.source }}</div>
      <div>改 public/config.json 里的 apiBase 后刷新页面即可生效，无需重新构建。</div>
    </footer>
  </main>
</template>
