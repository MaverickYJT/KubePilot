<script setup lang="ts">
import { computed } from 'vue'
import type { MetricValue } from '../../types/monitoring'

const props = defineProps<{ label: string; metric?: MetricValue | null; value?: number | null; unit: 'cores' | 'bytes' | 'count'; note?: string; tone?: 'green' | 'blue' | 'amber' }>()
const amount = computed(() => props.metric ? props.metric.value : props.value)
const shown = computed(() => {
  const value = amount.value
  if (value === null || value === undefined || !Number.isFinite(value)) return '—'
  if (props.unit === 'cores') return `${Number(value.toFixed(3))} cores`
  if (props.unit === 'bytes') {
    if (value >= 1024 ** 3) return `${(value / 1024 ** 3).toFixed(2)} GiB`
    if (value >= 1024 ** 2) return `${(value / 1024 ** 2).toFixed(1)} MiB`
    if (value >= 1024) return `${(value / 1024).toFixed(1)} KiB`
    return `${Number(value.toFixed(0))} B`
  }
  return String(value)
})
</script>

<template>
  <article class="monitor-metric" :class="`tone-${tone || 'green'}`">
    <div class="monitor-metric-label"><span>{{ label }}</span><i /></div>
    <strong>{{ shown }}</strong>
    <small v-if="note">{{ note }}</small>
    <small v-else-if="metric?.sample_time">采样于 {{ new Date(metric.sample_time).toLocaleTimeString('zh-CN') }}</small>
    <small v-else-if="amount === null">当前无指标数据</small>
  </article>
</template>
