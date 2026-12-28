<script setup lang="ts">
import type { MonitoringRange } from '../../types/monitoring'

defineProps<{ modelValue: MonitoringRange }>()
defineEmits<{ 'update:modelValue': [value: MonitoringRange] }>()
const ranges: Array<{ label: string; value: MonitoringRange }> = [
  { label: '1 小时', value: '1h' },
  { label: '6 小时', value: '6h' },
  { label: '24 小时', value: '24h' },
  { label: '7 天', value: '7d' },
]
</script>

<template>
  <el-radio-group :model-value="modelValue" size="small" @update:model-value="$emit('update:modelValue', $event as MonitoringRange)">
    <el-radio-button v-for="range in ranges" :key="range.value" :label="range.value">{{ range.label }}</el-radio-button>
  </el-radio-group>
</template>
