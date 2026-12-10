<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { fetchHealth } from '@/api/system'
import { useAuthStore } from '@/auth/store'
import { useConfigStore } from '@/stores/config'

const configStore = useConfigStore()
const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const online = ref(false)
const version = ref('')
let timer: number | undefined

const onLoginPage = computed(() => route.name === 'login')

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

async function logout() {
  // 服务端吊销本机凭据 + 删除 device.token，否则下次启动又自动进去了
  await auth.logout()
  await router.replace({ name: 'login' })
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
  <div class="app">
    <header v-if="!onLoginPage" class="app__bar">
      <div class="app__brand">
        <span class="app__logo">AIDA</span>
        <nav class="app__nav">
          <RouterLink to="/chat" class="app__link">聊天</RouterLink>
          <RouterLink to="/knowledge" class="app__link">知识库</RouterLink>
          <RouterLink to="/schedules" class="app__link">定时任务</RouterLink>
          <RouterLink to="/channels" class="app__link">渠道</RouterLink>
          <RouterLink to="/permissions" class="app__link">权限</RouterLink>
          <RouterLink to="/mcp" class="app__link">MCP</RouterLink>
          <RouterLink to="/skills" class="app__link">技能</RouterLink>
          <RouterLink to="/memory" class="app__link">记忆</RouterLink>
          <RouterLink v-if="auth.multiUser && auth.isAdmin" to="/users" class="app__link">账号</RouterLink>
          <RouterLink to="/settings" class="app__link">模型设置</RouterLink>
          <RouterLink to="/license" class="app__link">授权</RouterLink>
        </nav>
      </div>
      <div class="app__meta">
        <el-tag :type="online ? 'success' : 'danger'" effect="light" round size="small">
          {{ online ? '后端在线' : '后端离线' }}
        </el-tag>
        <el-tag v-if="version" type="info" effect="plain" round size="small">{{ version }}</el-tag>
        <span class="app__user">{{ auth.displayName }}</span>
        <el-button text size="small" @click="logout">退出</el-button>
      </div>
    </header>

    <main class="app__body">
      <RouterView />
    </main>
  </div>
</template>

<style scoped>
.app {
  height: 100%;
  display: flex;
  flex-direction: column;
  min-height: 0;
}

.app__bar {
  flex: 0 0 52px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 20px;
  background: #fff;
  border-bottom: 1px solid #e5e7eb;
}

.app__brand {
  display: flex;
  align-items: center;
  gap: 20px;
}

.app__logo {
  font-weight: 700;
  letter-spacing: 2px;
  color: #312e81;
}

.app__nav {
  display: flex;
  gap: 14px;
}

.app__link {
  font-size: 13px;
  color: #4b5563;
  text-decoration: none;
  padding: 4px 2px;
  border-bottom: 2px solid transparent;
}

.app__link.router-link-active {
  color: #4338ca;
  border-bottom-color: #4338ca;
}


.app__meta {
  display: flex;
  align-items: center;
  gap: 10px;
}

.app__user {
  font-size: 12px;
  color: #6b7280;
}

.app__body {
  flex: 1;
  min-height: 0;
  overflow: hidden;
}
</style>
