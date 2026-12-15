<script setup>
import PageHeading from '../../components/focusbuddy/PageHeading.vue'
import { DRAFT_SHELF } from '../../composables/draftShelf.js'
import { computed, inject, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import api from '../../api/focusbuddy.js'
import { authApi, authMessage } from '../../api/auth.js'
import WeChatDialog from '../../components/focusbuddy/WeChatDialog.vue'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import { wechatEnabled } from '../../constants/focusbuddy.js'
import { clearAssistantSessions } from '../../composables/taskWorkspace.js'

const router = useRouter()
const shelf = inject(DRAFT_SHELF)
const account = ref(null)
const username = ref('')
const currentPassword = ref('')
const password = ref('')
const busy = ref(false)
const error = ref('')
const notice = ref('')
const binding = ref(false)
const authenticated = computed(() => account.value?.identityMode === 'AUTHENTICATED')
const avatar = computed(() => Array.from(account.value?.displayName?.trim() || 'F')[0].toUpperCase())

let controller, disposed = false
async function refresh() {
  if (disposed) return
  controller?.abort()
  controller = new AbortController()
  const { signal } = controller
  try {
    const data = await api.getMe({ signal })
    if (!signal.aborted) account.value = data
  } catch (failure) {
    if (!signal.aborted) error.value = authMessage(failure)
  }
}
onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
})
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
    const cleared = !shelf.state.enabled || await shelf.configure(false)
    try { clearAssistantSessions(window.sessionStorage) } catch {}
    await router.replace({ name: 'focusbuddy-login', state: { draftCleanupFailed: !cleared } })
  })
}

async function onBound() {
  binding.value = false
  await refresh()
  notice.value = '微信已绑定。'
}
</script>

<template>
  <div class="fp-page fp-account">
    <PageHeading title="我的账户" />
    <div v-if="error" class="fp-inline-feedback" role="alert">{{ error }}</div>
    <div v-else-if="notice" class="fp-inline-feedback is-success" role="status">{{ notice }}</div>
    <div v-if="account" class="fp-settings-layout">
      <nav class="fp-settings-nav" aria-label="账户分类">
        <a href="#account-profile">个人资料</a>
        <a v-if="authenticated" href="#account-security">登录与安全</a>
        <a v-if="authenticated && wechatEnabled" href="#account-wechat">微信绑定</a>
        <a v-if="!authenticated" href="#account-local">本地体验</a>
        <a v-if="authenticated" href="#account-logout">退出登录</a>
      </nav>
      <div class="fp-settings-stack">
        <section id="account-profile" class="fp-panel fp-account-profile" aria-labelledby="account-profile-title">
          <div class="fp-account-person">
            <span class="fb-avatar" aria-hidden="true">{{ avatar }}</span>
            <div>
              <h2 id="account-profile-title">个人资料</h2>
              <strong>{{ account.displayName }}</strong>
              <p class="fp-account-copy">{{ authenticated ? 'FocusBuddy 个人账户' : '本地体验账户' }}</p>
            </div>
          </div>
          <div class="fp-account-status">
            <span class="fb-badge" :class="account.passwordEnabled ? 'fb-badge-success' : ''">用户名密码 {{ account.passwordEnabled ? '已设置' : '未设置' }}</span>
            <span v-if="wechatEnabled" class="fb-badge" :class="account.wechatBound ? 'fb-badge-success' : ''">微信 {{ account.wechatBound ? '已绑定' : '未绑定' }}</span>
          </div>
        </section>
        <template v-if="authenticated">
          <section id="account-security" class="fp-panel" aria-labelledby="account-security-title">
            <div class="fb-section-heading"><WorkspaceIcon name="shield" /><h2 id="account-security-title">登录与安全</h2></div>
            <p class="fp-account-copy">{{ account.passwordEnabled ? '更新用于登录的密码。' : '设置用户名和密码，添加一种登录方式。' }}</p>
            <form class="fp-account-form" @submit.prevent="savePassword">
              <fieldset :disabled="busy">
                <label v-if="account.passwordEnabled">当前密码
                  <input v-model="currentPassword" type="password" required autocomplete="current-password" maxlength="72" />
                </label>
                <label v-else>用户名
                  <input v-model="username" required spellcheck="false" autocapitalize="off" pattern="[A-Za-z0-9_]{3,32}" maxlength="32" autocomplete="username" />
                </label>
                <label>{{ account.passwordEnabled ? '新密码' : '密码' }}
                  <input v-model="password" type="password" required minlength="8" maxlength="72" autocomplete="new-password" />
                </label>
                <button class="fb-button fb-button-primary" :disabled="busy" type="submit">{{ account.passwordEnabled ? '修改密码' : '添加用户名和密码' }}</button>
              </fieldset>
            </form>
          </section>
          <section v-if="wechatEnabled" id="account-wechat" class="fp-panel" aria-labelledby="account-wechat-title">
            <h2 id="account-wechat-title">微信绑定</h2>
            <p class="fp-account-copy">{{ account.wechatBound ? '已绑定，可以使用微信扫码登录。' : account.passwordEnabled ? '绑定后可以使用微信扫码登录。' : '请先设置登录密码，再绑定微信。' }}</p>
            <button v-if="account.passwordEnabled && !account.wechatBound" class="fb-button fb-button-secondary" type="button"
              :disabled="busy" @click="binding = true">绑定微信</button>
            <WeChatDialog v-if="binding" binding @close="binding = false" @success="onBound" />
          </section>
          <section id="account-logout" class="fp-panel" aria-labelledby="account-logout-title">
            <h2 id="account-logout-title">退出登录</h2>
            <p class="fp-account-copy">退出当前设备上的账户。退出成功后将关闭并清除此账号的本机草稿，待核对的提交请求仍保留。</p>
            <button class="fb-button fb-button-secondary" type="button" :disabled="busy" @click="logout">
              <WorkspaceIcon name="logout" />退出登录
            </button>
          </section>
        </template>
        <section v-else id="account-local" class="fp-panel" aria-labelledby="account-local-title">
          <div class="fb-section-heading"><WorkspaceIcon name="shield" /><h2 id="account-local-title">本地体验</h2></div>
          <p class="fp-account-copy">你正在本地体验 FocusBuddy。登录方式与账户安全设置适用于个人账户。</p>
        </section>
      </div>
    </div>
    <div v-else-if="!error" class="fp-panel fp-account-copy" role="status">正在加载账户…</div>
  </div>
</template>

<style scoped>
.fp-account-profile, .fp-account-person, .fp-account-status { display: flex; align-items: center; gap: 12px; }
.fp-account-profile { justify-content: space-between; flex-wrap: wrap; }
.fp-account-person { min-width: 0; }
.fp-account-person h2 { overflow-wrap: anywhere; }
.fp-account-person .fb-avatar { width: 48px; height: 48px; flex-shrink: 0; font-size: 17px; }
.fp-account-status { flex-wrap: wrap; gap: 6px; }
.fp-account-status .fb-badge { border-color: var(--fb-border); border-radius: 99px; padding: 3px 9px; font-size: 12px; }
.fp-account-copy { margin-top: 6px; color: var(--fb-text-muted); font-size: 13px; }
#account-logout { margin-top: 12px; border-top: 3px solid var(--fb-border-strong); }
#account-logout .fb-button, #account-wechat .fb-button { margin-top: 16px; }
.fb-section-heading svg { width: 18px; height: 18px; color: var(--fb-text-muted); }
.fp-account-form fieldset { display: grid; grid-template-columns: minmax(0, 1fr); justify-items: start; gap: 14px; margin-top: 18px; }
.fp-account-form fieldset > label { display: grid; width: min(100%, 340px); gap: 6px; margin: 0; }
.fp-account .fp-account-form input { border-color: var(--fb-editor-border); border-radius: var(--fb-editor-radius); background: var(--fb-editor-bg); }
.fp-account .fp-account-form input:focus { outline: 2px solid transparent; border-color: var(--fb-editor-focus); box-shadow: 0 0 0 3px var(--fb-editor-visible-ring); background: var(--fb-bg); }
@media (forced-colors: active) { .fp-account .fp-account-form input:focus { outline-color: Highlight; } }
</style>
