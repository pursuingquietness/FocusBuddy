<script setup>
import CompanionOrb from './CompanionOrb.vue'
import IcpFooter from './IcpFooter.vue'
import WorkspaceIcon from './WorkspaceIcon.vue'
</script>

<template>
  <div class="fb-auth-shell">
    <main class="fb-login">
      <div class="fb-welcome">
        <div class="fb-brand">
          <span class="fb-brand-mark"><WorkspaceIcon name="check" /></span>
          FocusBuddy
        </div>
        <div class="fb-orbit" aria-hidden="true">
          <CompanionOrb />
          <span /><span /><span />
        </div>
        <p>不必一口气做完，<br />我们先开始一小步。</p>
      </div>
      <slot />
    </main>
    <IcpFooter />
  </div>
</template>
