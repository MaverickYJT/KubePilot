<script setup lang="ts">
const props = defineProps<{ value?: string | boolean | null; label?: string }>()

const tone = () => {
  const value = String(props.value ?? '').toLowerCase()
  if (!value) return 'unknown'
  if (['true', 'ready', 'connected', 'ok', 'healthy', 'up'].includes(value)) return 'good'
  if (['false', 'notready', 'disconnected', 'error', 'failed', 'down'].includes(value)) return 'bad'
  return value === 'pending' || value === 'warning' ? 'warn' : 'unknown'
}
const text = () => props.label ?? (props.value === true ? '正常' : props.value === false ? '异常' : props.value || '未知')
</script>

<template>
  <span class="status-pill" :class="`status-${tone()}`"><i />{{ text() }}</span>
</template>
