<script setup>
import DateTimePicker from './DateTimePicker.vue'

const date = defineModel({ type: String })
</script>

<template>
  <DateTimePicker v-model="date" date-only :clearable="false" placeholder="选择日期" />
</template>
