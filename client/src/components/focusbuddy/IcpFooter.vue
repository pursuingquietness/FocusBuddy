<script setup>
import { computed } from 'vue'
import { icpRecord, ICP_RECORD_URL } from '../../constants/focusbuddy.js'

const props = defineProps({
  record: { type: String, default: icpRecord },
  href: { type: String, default: ICP_RECORD_URL },
})
const label = computed(() => String(props.record ?? '').trim())
</script>

<template>
  <footer v-if="label" class="fb-icp-footer">
    <a class="fb-icp-link" :href="href" target="_blank" rel="noopener noreferrer">{{ label }}</a>
  </footer>
</template>
