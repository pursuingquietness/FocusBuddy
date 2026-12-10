<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { authApi, authMessage } from '../../api/auth.js'
import api, { isTrustedUser } from '../../api/focusbuddy.js'

const props = defineProps({ binding: Boolean })
const emit = defineEmits(['close', 'success'])
const dialog = ref(null)
const ticket = ref(null)
const password = ref('')
const state = ref('IDLE')
const error = ref('')
const labels = {
  IDLE: '验证当前密码后生成绑定码。',
  CREATING: '正在生成小程序码…',
  WAITING: '等待微信扫码。',
  PENDING: '已扫码，请在小程序中核对校验码并确认。',
  APPROVED: '已确认，正在完成网页授权…',
  CONSUMED: props.binding ? '微信已绑定。' : '登录成功。',
  CANCELLED: '请求已取消。',
  EXPIRED: '小程序码已过期。',
  CONFLICT: '该微信已绑定其他账户，或当前账户已绑定另一微信。',
  ERROR: '暂时无法完成扫码。'
}
const activeStates = ['WAITING', 'PENDING', 'APPROVED']
const retryStates = ['IDLE', 'CANCELLED', 'EXPIRED', 'CONFLICT', 'ERROR']
let timer
let request
let closed = false

onMounted(() => {
  dialog.value.showModal()
  if (!props.binding) generate()
})

onBeforeUnmount(() => {
  closed = true
  clearTimeout(timer)
  request?.abort()
  if (ticket.value && activeStates.includes(state.value)) cancelQuietly(ticket.value.scene)
})

function cancelQuietly(scene) {
  authApi.cancelWeChat(scene).catch(() => {})
}

async function generate() {
  if (!retryStates.includes(state.value)) return
  error.value = ''
  state.value = 'CREATING'
  ticket.value = null
  try {
    const result = await authApi.createWeChat(props.binding ? { password: password.value } : undefined)
    if (closed) {
      cancelQuietly(result.scene)
      return
    }
    ticket.value = result
    state.value = 'WAITING'
    schedulePoll()
  } catch (failure) {
    if (!closed) {
      state.value = 'ERROR'
      error.value = authMessage(failure)
    }
  } finally {
    password.value = ''
  }
}

function schedulePoll(delay = 2000) {
  if (!closed) timer = setTimeout(poll, delay)
}

async function poll() {
  if (closed || !ticket.value) return
  const scene = ticket.value.scene
  request = new AbortController()
  const signal = request.signal
  try {
    let result = await authApi.weChatStatus(scene, signal)
    if (closed) return
    if (result.state === 'APPROVED') {
      state.value = 'APPROVED'
      result = await authApi.consumeWeChat(scene, signal)
    }
    if (closed) return
    error.value = ''
    state.value = result.state
    if (result.state === 'CONSUMED') completed()
    else if (activeStates.includes(result.state)) schedulePoll()
  } catch (failure) {
    if (closed) return
    const status = failure.response?.status
    if (!props.binding && state.value === 'APPROVED') {
      try {
        if (isTrustedUser(await api.getMe({ signal }))) {
          completed()
          return
        }
      } catch { /* Poll again if the connection is still unavailable. */ }
    }
    if (closed) return
    if (status === 404) {
      state.value = 'EXPIRED'
    } else if (status === 429 || status === 409 || status >= 500 || !status) {
      error.value = status === 409 ? '' : '连接暂时不可用，正在重试。'
      schedulePoll(3500)
    } else {
      state.value = 'ERROR'
      error.value = authMessage(failure)
    }
  }
}

function completed() {
  if (closed) return
  state.value = 'CONSUMED'
  error.value = ''
  timer = setTimeout(() => emit('success'), 400)
}
</script>

<template>
  <Teleport to="body">
    <dialog ref="dialog" class="fb-auth-card fb-wechat-dialog" aria-labelledby="fb-wechat-title" @cancel.prevent="emit('close')">
      <h2 id="fb-wechat-title">{{ binding ? '绑定微信' : '微信扫码登录' }}</h2>
      <p aria-live="polite">{{ labels[state] }}</p>
      <template v-if="ticket && activeStates.includes(state)">
        <img class="fb-wechat-image" :src="ticket.image" width="240" height="240" alt="用微信扫描的小程序码" />
        <p>校验码 <strong>{{ ticket.confirmationCode }}</strong></p>
        <p class="fb-auth-muted">仅确认你在这台设备上主动发起的请求。小程序上的校验码须与这里一致。</p>
      </template>
      <p v-if="error" role="alert">{{ error }}</p>
      <form v-if="retryStates.includes(state)" class="fb-auth-form" @submit.prevent="generate">
        <label v-if="binding">当前密码
          <input v-model="password" type="password" required maxlength="72" autocomplete="current-password" />
        </label>
        <button class="fb-auth-primary" type="submit">{{ state === 'IDLE' ? '生成小程序码' : '重新生成小程序码' }}</button>
      </form>
      <button class="fb-auth-secondary fb-wechat-close" type="button" @click="emit('close')">关闭</button>
    </dialog>
  </Teleport>
</template>

<style src="../../styles/focusbuddy-auth.css"></style>
