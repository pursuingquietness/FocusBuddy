<script setup>
import { useRoute, useRouter } from 'vue-router'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import { focusBuddyDestination } from '../../router/routes.js'

const route = useRoute()
const router = useRouter()
</script>

<template>
  <main class="fb-login">
    <section class="fb-auth-card" role="alert">
      <p class="fb-auth-brand"><span class="fb-auth-mark"><WorkspaceIcon name="check" /></span><span>FocusBuddy</span></p>
      <h1>{{ route.query.reason === 'forbidden' ? '当前账号没有访问权限' : '暂时无法验证登录状态' }}</h1>
      <p class="fb-auth-muted">{{ route.query.reason === 'forbidden' ? '请确认账号权限后再试。' : '请检查网络连接。重试只会重新读取页面，不会提交操作。' }}</p>
      <div class="fb-auth-action">
        <button class="fb-auth-primary" type="button" @click="router.replace(focusBuddyDestination(router, route.query.next))">重试</button>
      </div>
    </section>
  </main>
</template>
