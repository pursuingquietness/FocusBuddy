<script setup>
import { ArrowRight, LockKeyhole, UserRound } from 'lucide-vue-next'
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { authApi, authMessage } from '../../api/auth.js'
import { focusBuddyDestination } from '../../router/routes.js'
import WeChatDialog from '../../components/focusbuddy/WeChatDialog.vue'
import AuthLayout from '../../components/focusbuddy/AuthLayout.vue'
import { wechatEnabled } from '../../constants/focusbuddy.js'

const router = useRouter()
const route = useRoute()
const draftCleanupFailed = globalThis.history?.state?.draftCleanupFailed === true
const registering = ref(false)
const username = ref('')
const password = ref('')
const busy = ref(false)
const error = ref('')
const scanning = ref(false)

function toggleMode() {
  registering.value = !registering.value
  password.value = ''
  error.value = ''
}

async function enterWorkspace() {
  scanning.value = false
  await router.replace(focusBuddyDestination(router, route.query.next))
}

async function submit() {
  if (busy.value) return
  error.value = ''
  busy.value = true
  try {
    const action = registering.value ? authApi.register : authApi.login
    await action({ username: username.value, password: password.value })
    password.value = ''
    await enterWorkspace()
  } catch (failure) {
    error.value = authMessage(failure)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <AuthLayout>
    <section class="fb-auth-card" aria-labelledby="auth-title">
      <h1 id="auth-title" :key="registering" aria-live="polite">{{ registering ? '创建账户' : '欢迎回来' }}</h1>
      <p v-if="draftCleanupFailed" class="fb-auth-error" role="alert">已退出，但浏览器未能清除本机草稿。请检查存储权限，重新登录原账号后在偏好中清除。</p>
      <p class="fb-auth-muted">{{ registering ? '注册后就能保存任务和专注记录。' : '登录 FocusBuddy，继续你的计划。' }}</p>
      <form class="fb-auth-form" :aria-busy="busy" @submit.prevent="submit">
        <label>用户名
          <span class="fb-auth-input">
            <UserRound :size="18" aria-hidden="true" />
            <input v-model="username" placeholder="输入用户名" autocomplete="username" spellcheck="false" autocapitalize="off" required pattern="[A-Za-z0-9_]{3,32}" maxlength="32" />
          </span>
        </label>
        <label>密码
          <span class="fb-auth-input">
            <LockKeyhole :size="18" aria-hidden="true" />
            <input v-model="password" placeholder="输入密码" type="password" :autocomplete="registering ? 'new-password' : 'current-password'"
              required maxlength="72" :minlength="registering ? 8 : 1" />
          </span>
        </label>
        <p v-if="registering" class="fb-auth-muted">用户名使用 3–32 位字母、数字或下划线。密码至少 8 个字符，最多 72 个 UTF-8 字节。</p>
        <p v-if="error" class="fb-auth-error" role="alert">{{ error }}</p>
        <button class="fb-auth-primary" type="submit" :disabled="busy">
          {{ busy ? '请稍候…' : registering ? '注册并登录' : '登录' }}
          <ArrowRight v-if="!busy" :size="18" aria-hidden="true" />
        </button>
        <button class="fb-auth-switch" type="button" :disabled="busy" @click="toggleMode">
          {{ registering ? '已有账户，返回登录' : '注册新账户' }}
        </button>
      </form>
      <template v-if="wechatEnabled">
        <button class="fb-auth-secondary fb-wechat-entry" type="button" :disabled="busy" @click="scanning = true">微信扫码登录</button>
        <WeChatDialog v-if="scanning" @close="scanning = false" @success="enterWorkspace" />
      </template>
    </section>
  </AuthLayout>
</template>
