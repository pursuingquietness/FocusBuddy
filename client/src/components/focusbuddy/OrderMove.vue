<script setup>
defineProps({ label: String, up: Boolean, down: Boolean, disabled: Boolean })
const emit = defineEmits(['move'])
</script>

<template>
  <div class="fb-order-move">
    <button type="button" class="fb-button fb-button-secondary" :disabled="disabled || !up"
      :aria-label="'上移「' + label + '」'" @click="emit('move', -1)">上移</button>
    <button type="button" class="fb-button fb-button-secondary" :disabled="disabled || !down"
      :aria-label="'下移「' + label + '」'" @click="emit('move', 1)">下移</button>
  </div>
</template>

<style scoped>
.fb-order-move { display: flex; flex-wrap: wrap; gap: 6px; margin-block: 4px; }
.fb-order-move button { padding: 4px 10px; min-height: 32px; }
</style>
