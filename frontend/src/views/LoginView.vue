<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '@/auth/store'

const auth = useAuthStore()
const router = useRouter()
const route = useRoute()

const username = ref('')
const password = ref('')
const error = ref('')

async function submit() {
  error.value = ''
  if (!username.value || !password.value) {
    error.value = '请输入用户名和密码'
    return
  }
  const ok = await auth.login(username.value, password.value)
  if (!ok) {
    error.value = auth.error || '登录失败'
    return
  }
  const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/chat'
  await router.replace(redirect)
}
</script>

<template>
  <div class="login">
    <div class="login__card">
      <h1 class="login__title">AIDA</h1>
      <p class="login__subtitle">本机个人 Agent · M1</p>

      <el-form label-position="top" @submit.prevent="submit">
        <el-form-item label="用户名">
          <el-input v-model="username" autocomplete="username" @keyup.enter="submit" />
        </el-form-item>
        <el-form-item label="密码">
          <el-input
            v-model="password"
            type="password"
            show-password
            autocomplete="current-password"
            @keyup.enter="submit"
          />
        </el-form-item>
      </el-form>

      <el-alert v-if="error" type="error" :closable="false" show-icon :title="error" class="login__error" />

      <el-button type="primary" class="login__submit" :loading="auth.loading" @click="submit">
        登录
      </el-button>

      <p class="login__hint">账号来自 `.env` 的 AIDA_ADMIN_USERNAME / AIDA_ADMIN_PASSWORD_HASH</p>
    </div>
  </div>
</template>

<style scoped>
.login {
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(160deg, #eef2ff, #f8fafc 60%);
}

.login__card {
  width: min(360px, calc(100vw - 32px));
  padding: 28px;
  border-radius: 16px;
  background: #fff;
  box-shadow: 0 18px 50px rgba(15, 23, 42, 0.12);
}

.login__title {
  margin: 0;
  font-size: 26px;
  letter-spacing: 2px;
  color: #312e81;
}

.login__subtitle {
  margin: 4px 0 20px;
  font-size: 13px;
  color: #6b7280;
}

.login__error {
  margin-bottom: 12px;
}

.login__submit {
  width: 100%;
}

.login__hint {
  margin: 16px 0 0;
  font-size: 11px;
  color: #9ca3af;
  line-height: 1.6;
}
</style>
