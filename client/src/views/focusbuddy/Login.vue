<script setup>
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { authApi, authMessage } from '../../api/auth.js'
import { focusBuddyDestination } from '../../router/routes.js'
import WeChatDialog from '../../components/focusbuddy/WeChatDialog.vue'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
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
  <main class="fb-login">
    <section class="fb-auth-card" aria-labelledby="auth-title">
      <p class="fb-auth-brand"><span class="fb-auth-mark"><WorkspaceIcon name="check" /></span><span>FocusBuddy</span></p>
      <h1 id="auth-title">{{ registering ? '创建账户' : '登录 FocusBuddy' }}</h1>
      <p v-if="draftCleanupFailed" class="fb-auth-error" role="alert">已退出，但浏览器未能清除本机草稿。请检查存储权限，重新登录原账号后在偏好中清除。</p>
      <p class="fb-auth-muted">进入你的任务与专注工作台。</p>
      <form class="fb-auth-form" @submit.prevent="submit">
        <label>用户名
          <input v-model="username" autocomplete="username" spellcheck="false" autocapitalize="off" required pattern="[A-Za-z0-9_]{3,32}" maxlength="32" />
        </label>
        <label>密码
          <input v-model="password" type="password" :autocomplete="registering ? 'new-password' : 'current-password'"
            required maxlength="72" :minlength="registering ? 8 : 1" />
        </label>
        <p v-if="registering" class="fb-auth-muted">用户名使用 3–32 位字母、数字或下划线。密码至少 8 个字符，最多 72 个 UTF-8 字节。</p>
        <p v-if="error" class="fb-auth-error" role="alert">{{ error }}</p>
        <button class="fb-auth-primary" type="submit" :disabled="busy">{{ registering ? '注册并登录' : '登录' }}</button>
        <button class="fb-auth-secondary" type="button" :disabled="busy" @click="toggleMode">
          {{ registering ? '已有账户，返回登录' : '注册新账户' }}
        </button>
      </form>
      <template v-if="wechatEnabled">
        <button class="fb-auth-secondary fb-wechat-entry" type="button" :disabled="busy" @click="scanning = true">微信扫码登录</button>
        <WeChatDialog v-if="scanning" @close="scanning = false" @success="enterWorkspace" />
      </template>
    </section>
  </main>
</template>
