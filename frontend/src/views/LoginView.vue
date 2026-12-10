<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '@/auth/store'
import { setupStatus } from '@/auth/api'

const auth = useAuthStore()
const router = useRouter()
const route = useRoute()

const username = ref('')
const password = ref('')
const confirm = ref('')
const displayName = ref('')
const remember = ref(true)
const error = ref('')
/** 首次启动：库里没有账号 → 显示"创建管理员" */
const setupRequired = ref(false)
const checked = ref(false)

onMounted(async () => {
  try {
    const status = await setupStatus()
    setupRequired.value = status.required
    if (status.required) {
      displayName.value = '管理员'
    }
  } catch {
    // 后端没起来时按普通登录处理，提交时会给出更具体的错误
  } finally {
    checked.value = true
  }
})

function done() {
  const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/chat'
  void router.replace(redirect)
}

async function submitLogin() {
  error.value = ''
  if (!username.value || !password.value) {
    error.value = '请输入用户名和密码'
    return
  }
  if (!(await auth.login(username.value, password.value, remember.value))) {
    error.value = auth.error || '登录失败'
    return
  }
  done()
}

async function submitSetup() {
  error.value = ''
  if (!username.value || !password.value) {
    error.value = '请输入用户名和密码'
    return
  }
  if (password.value.length < 8) {
    error.value = '密码至少 8 位'
    return
  }
  if (password.value !== confirm.value) {
    error.value = '两次输入的密码不一致'
    return
  }
  if (!(await auth.setupAdmin(username.value, password.value, displayName.value))) {
    error.value = auth.error || '创建失败'
    return
  }
  done()
}
</script>

<template>
  <div class="login">
    <div class="login__card">
      <h1 class="login__title">AIDA</h1>
      <p class="login__subtitle">
        {{ setupRequired ? '首次使用 · 创建本机管理员' : '本机个人 Agent' }}
      </p>

      <el-form v-if="checked" label-position="top" @submit.prevent="setupRequired ? submitSetup() : submitLogin()">
        <el-form-item label="用户名">
          <el-input v-model="username" autocomplete="username" @keyup.enter="setupRequired ? submitSetup() : submitLogin()" />
        </el-form-item>

        <el-form-item v-if="setupRequired" label="显示名">
          <el-input v-model="displayName" maxlength="64" />
        </el-form-item>

        <el-form-item label="密码">
          <el-input
            v-model="password"
            type="password"
            show-password
            :autocomplete="setupRequired ? 'new-password' : 'current-password'"
            @keyup.enter="setupRequired ? submitSetup() : submitLogin()"
          />
        </el-form-item>

        <el-form-item v-if="setupRequired" label="确认密码">
          <el-input v-model="confirm" type="password" show-password autocomplete="new-password" />
        </el-form-item>

        <el-checkbox v-if="!setupRequired" v-model="remember" class="login__remember">
          记住此设备（换机或退出登录后需重新输入密码）
        </el-checkbox>
      </el-form>

      <el-alert v-if="error" type="error" :closable="false" show-icon :title="error" class="login__error" />

      <el-button
        type="primary"
        class="login__submit"
        :loading="auth.loading"
        @click="setupRequired ? submitSetup() : submitLogin()"
      >
        {{ setupRequired ? '创建管理员并进入' : '登录' }}
      </el-button>

      <p class="login__hint">
        {{ setupRequired
          ? '账号与密码只保存在本机 SQLite，不会上传。创建后可在「账号」页继续添加成员并分配权限。'
          : '忘记密码：用另一位管理员在「账号」页重置，或删除本地 aida.db 重新初始化（会丢数据）。' }}
      </p>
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
  width: min(380px, calc(100vw - 32px));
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

.login__remember {
  margin-bottom: 14px;
  font-size: 13px;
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
