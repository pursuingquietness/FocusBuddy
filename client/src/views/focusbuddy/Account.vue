<script setup>
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import api from '../../api/focusbuddy.js'
import { authApi, authMessage } from '../../api/auth.js'
import WeChatDialog from '../../components/focusbuddy/WeChatDialog.vue'
import { wechatEnabled } from '../../constants/focusbuddy.js'
import { clearAssistantSessions } from '../../composables/taskWorkspace.js'

const router = useRouter()
const account = ref(null)
const username = ref('')
const currentPassword = ref('')
const password = ref('')
const busy = ref(false)
const error = ref('')
const notice = ref('')
const binding = ref(false)

async function refresh() {
  try { account.value = await api.getMe() }
  catch (failure) { error.value = authMessage(failure) }
}
onMounted(refresh)

async function run(action) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  notice.value = ''
  try { await action() }
  catch (failure) { error.value = authMessage(failure) }
  finally { busy.value = false }
}

function savePassword() {
  return run(async () => {
    if (account.value.passwordEnabled) {
      await authApi.changePassword({ currentPassword: currentPassword.value, newPassword: password.value })
    } else {
      await authApi.addPassword({ username: username.value, password: password.value })
    }
    currentPassword.value = password.value = ''
    await refresh()
    notice.value = '已保存登录密码。'
  })
}

function logout() {
  return run(async () => {
    await authApi.logout()
    try { clearAssistantSessions(window.sessionStorage) } catch {}
    await router.replace({ name: 'focusbuddy-login' })
  })
}

async function onBound() {
  binding.value = false
  await refresh()
  notice.value = '微信已绑定。'
}
</script>

<template>
  <section class="fb-auth-card fb-account" aria-labelledby="account-title">
    <h1 id="account-title">我的账户</h1>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <template v-if="account">
      <p class="fb-auth-muted">{{ account.displayName }}</p>
      <p>用户名密码 {{ account.passwordEnabled ? '已设置' : '未设置' }}</p>
      <template v-if="account.identityMode === 'AUTHENTICATED'">
        <template v-if="wechatEnabled">
          <p>微信 {{ account.wechatBound ? '已绑定' : '未绑定' }}</p>
          <button v-if="account.passwordEnabled && !account.wechatBound" class="fb-auth-secondary" type="button"
            :disabled="busy" @click="binding = true">绑定微信</button>
          <WeChatDialog v-if="binding" binding @close="binding = false" @success="onBound" />
        </template>
        <form class="fb-auth-form" @submit.prevent="savePassword">
          <label v-if="account.passwordEnabled">当前密码
            <input v-model="currentPassword" type="password" required autocomplete="current-password" maxlength="72" />
          </label>
          <label v-else>用户名
            <input v-model="username" required pattern="[A-Za-z0-9_]{3,32}" maxlength="32" autocomplete="username" />
          </label>
          <label>{{ account.passwordEnabled ? '新密码' : '密码' }}
            <input v-model="password" type="password" required minlength="8" maxlength="72" autocomplete="new-password" />
          </label>
          <button class="fb-auth-primary" :disabled="busy">{{ account.passwordEnabled ? '修改密码' : '添加用户名和密码' }}</button>
        </form>
        <button class="fb-auth-secondary" type="button" :disabled="busy" @click="logout">退出登录</button>
      </template>
      <p v-else>当前使用本地开发身份。</p>
    </template>
  </section>
</template>

<style src="../../styles/focusbuddy-auth.css"></style>
