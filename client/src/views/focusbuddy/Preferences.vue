<script setup>
import PageHeading from '../../components/focusbuddy/PageHeading.vue'
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import api, { isTrustedUser, readCurrentUser } from '../../api/focusbuddy.js'
import { replyStyles, replyStyleValue } from '../../constants/focusbuddy.js'
import DeviceOptions from '../../components/focusbuddy/DeviceOptions.vue'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
const user = ref(null), saved = ref(null), draft = ref('简短'), confirmRemove = ref(false)
const loaded = ref(false), busy = ref(''), error = ref(''), notice = ref(''), uncertain = ref(false), online = ref(navigator.onLine)
const locked = computed(() => !loaded.value || !!busy.value || !online.value || uncertain.value)
const maySave = computed(() => !locked.value && replyStyles.includes(draft.value) && draft.value !== saved.value)
const badge = computed(() => uncertain.value ? '结果待核对' : !loaded.value ? '尚未读取' : saved.value ? '已保存 · ' + saved.value : '未设置')
let controller, disposed = false
const current = request => !disposed && controller === request && !request.signal.aborted
function begin(action) {
  controller?.abort(); controller = new AbortController()
  busy.value = action; error.value = ''; notice.value = ''
  return controller
}
function identityFailure(failure) { return failure.code === 'IDENTITY_CHANGED' || failure.code === 'FORBIDDEN' || failure.response?.status === 403 }
function hideOldIdentity(failure) {
  user.value = null; saved.value = null; loaded.value = false; draft.value = '简短'; uncertain.value = false; confirmRemove.value = false
  error.value = failure.code === 'IDENTITY_CHANGED' ? '当前身份已变化，旧偏好已清除，请重新读取。' : '当前登录状态不可用，请重新登录或刷新页面。'
}
async function load() {
  if (disposed || busy.value) return
  const request = begin('loading')
  loaded.value = false; confirmRemove.value = false
  try {
    if (!online.value) throw new Error('OFFLINE')
    const result = await readCurrentUser(api, options => api.listPreferences(options), user.value?.id, { signal: request.signal })
    if (!current(request)) return
    const value = replyStyleValue(result.data)
    user.value = result.user; saved.value = value; draft.value = value ?? '简短'; loaded.value = true; uncertain.value = false
    notice.value = '已从服务端重新读取偏好。'
  } catch (failure) {
    if (!current(request)) return
    if (identityFailure(failure)) hideOldIdentity(failure)
    else error.value = '暂时无法读取有效偏好，请检查服务后重新读取；尚未确认当前配置。'
  } finally { if (current(request)) busy.value = '' }
}
async function verifyOwner(owner, request) {
  const actual = await api.getMe({ signal: request.signal })
  if (!isTrustedUser(actual)) throw Object.assign(new Error('FORBIDDEN'), { code: 'FORBIDDEN' })
  if (actual.id !== owner) throw Object.assign(new Error('IDENTITY_CHANGED'), { code: 'IDENTITY_CHANGED' })
}
async function update(action) {
  if (disposed || locked.value || (action === 'save' ? !maySave.value : !saved.value || !confirmRemove.value)) return
  const owner = user.value.id, value = draft.value, request = begin(action)
  let writeStarted = false
  try {
    await verifyOwner(owner, request)
    if (!current(request)) return
    writeStarted = true
    const result = action === 'save' ? await api.setReplyStyle(value, { signal: request.signal }) : await api.deleteReplyStyle({ signal: request.signal })
    if (!current(request)) return
    await verifyOwner(owner, request)
    if (!current(request)) return
    if (action === 'save' && replyStyleValue([result]) !== value) throw Object.assign(new Error('Invalid saved preference'), { code: 'INVALID_PREFERENCE_RESPONSE' })
    saved.value = action === 'save' ? value : null; draft.value = saved.value ?? '简短'; uncertain.value = false
    notice.value = action === 'save' ? '偏好已保存。刷新后会重新读取真实配置。' : '偏好已移除，当前为未设置。'
  } catch (failure) {
    if (!current(request)) return
    if (identityFailure(failure)) hideOldIdentity(failure)
    else if (writeStarted && failure.response?.status !== 400) {
      uncertain.value = true
      error.value = '本次操作结果尚未确认。请先重新读取偏好核对，不会自动重复提交。'
    } else error.value = '偏好操作未完成，请检查连接和允许值后重试。'
  } finally {
    if (current(request)) { busy.value = ''; confirmRemove.value = false }
  }
}
const networkChanged = () => { online.value = navigator.onLine }
onMounted(() => { window.addEventListener('online', networkChanged); window.addEventListener('offline', networkChanged); load() })
onBeforeUnmount(() => { disposed = true; controller?.abort(); window.removeEventListener('online', networkChanged); window.removeEventListener('offline', networkChanged) })
</script>

<template>
  <div class="fp-page">
    <PageHeading title="偏好设置">
      <button class="fb-icon-button" title="重新读取偏好" :disabled="!!busy || !online" @click="load"><WorkspaceIcon name="reset" /><span class="fb-sr-only">重新读取偏好</span></button>
    </PageHeading>
    <div class="fp-live-feedback"><p v-if="!online" role="status">网络已断开，恢复连接后请手动重试。</p><p v-if="busy" role="status">{{ busy === 'loading' ? '正在读取偏好…' : busy === 'save' ? '正在保存偏好…' : '正在移除偏好…' }}</p><p v-if="error" class="fp-inline-feedback" role="alert">{{ error }}</p><p v-if="notice" class="fp-inline-feedback is-success" role="status">{{ notice }}</p><p v-if="uncertain && saved" class="fp-caption">上次确认：{{ saved }}。当前持久化结果需重新读取核对。</p></div>
      <div class="fp-settings-layout" :aria-busy="!!busy">
        <nav class="fp-settings-nav" aria-label="偏好分类">
          <a href="#pref-reply-style">回复风格</a>
          <a href="#pref-reminders">账号提醒</a>
          <a href="#pref-device">本机选项</a>
          <a href="#pref-drafts">草稿恢复</a>
        </nav>
        <div class="fp-settings-stack">
          <form id="pref-reply-style" class="fp-panel fp-preference-form" @submit.prevent="update('save')"><div class="fp-panel-heading"><h2>回复风格</h2><span class="fb-badge" :data-tone="uncertain ? 'warning' : saved ? 'success' : undefined">{{ badge }}</span></div>
            <span class="pref-tag">跟随账号 · 需保存</span>
            <p class="fp-muted">只影响助手回复的详细程度，不改变任务、步骤或专注状态。</p><fieldset class="fp-preference-options" :disabled="locked"><legend class="fb-sr-only">选择回复风格</legend><label :class="{ 'is-selected': draft === '简短' }"><input v-model="draft" type="radio" name="reply-style" value="简短" /><span><strong>简短</strong><small>先给出要点，减少阅读负担。</small></span><WorkspaceIcon name="tasks" /></label><label :class="{ 'is-selected': draft === '详细' }"><input v-model="draft" type="radio" name="reply-style" value="详细" /><span><strong>详细</strong><small>补充解释，帮助理解建议的原因。</small></span><WorkspaceIcon name="book" /></label></fieldset><div class="fp-reply-preview"><span class="fp-overline">回复样例 · 固定文案，不调用模型</span><p>{{ draft === '简短' ? '先打开论文，标出一段你愿意分享的内容。' : '先打开论文，不需要从头读完。找出一段你愿意分享的内容并标记下来，再用一句话写下你想讨论的观点。这样可以先确定一个具体的起点。' }}</p></div><div class="fp-actions fp-separated"><button class="fb-button fb-button-primary" :disabled="!maySave" type="submit">保存偏好</button><span class="fp-muted">{{ !loaded ? '请先读取有效配置' : uncertain ? '请先核对本次操作结果' : draft === saved ? '当前选择与已保存记录一致' : '当前选择尚未保存' }}</span></div>
            <div class="fp-separated"><button class="fb-button fp-remove-preference" type="button" :disabled="locked || !saved" @click="confirmRemove = true">移除已保存的偏好</button><div v-if="confirmRemove" class="fp-confirm"><p>确认移除回复风格？仅清除这一项明确偏好。</p><div class="fp-actions"><button class="fb-button fb-button-secondary" type="button" :disabled="!!busy" @click="confirmRemove = false">保留</button><button class="fb-button fb-button-primary" type="button" @click="update('delete')" :disabled="locked">确认移除偏好</button></div></div></div>
          </form>
          <DeviceOptions />
        </div>
      </div>
  </div>
</template>
