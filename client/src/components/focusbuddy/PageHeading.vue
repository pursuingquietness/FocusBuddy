<script setup>
import { inject } from 'vue'

defineProps({ title: String })
const target = inject('focusbuddyHeading', null)
</script>

<template>
  <Teleport :to="target" :disabled="!target" defer>
    <header class="fp-page-heading">
      <h1 v-if="title">{{ title }}</h1>
      <slot />
    </header>
  </Teleport>
</template>
