<script setup lang="ts">
import { computed } from 'vue'
import { use } from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import VChart from 'vue-echarts'
import type { Sample } from '../../types/monitoring'
import { normalizeSamples } from '../../api/monitoring'

use([LineChart, GridComponent, TooltipComponent, CanvasRenderer])
const props = defineProps<{ title: string; samples: Sample[] | null; unit: 'cores' | 'bytes'; loading?: boolean; error?: string; rangeLabel?: string }>()
const points = computed(() => normalizeSamples(props.samples))
const axisUnit = computed(() => props.unit === 'cores' ? 'cores' : 'MiB')
const option = computed(() => {
  const data = points.value.map((sample) => [new Date(sample.timestamp).getTime(), props.unit === 'bytes' ? sample.value / 1024 ** 2 : sample.value])
  return {
    animation: false,
    grid: { left: 60, right: 20, top: 24, bottom: 36 },
    tooltip: { trigger: 'axis', valueFormatter: (value: number) => `${Number(value).toFixed(props.unit === 'bytes' ? 1 : 3)} ${axisUnit.value}` },
    xAxis: { type: 'time', axisLabel: { color: '#89948e', fontSize: 10 }, axisLine: { lineStyle: { color: '#e5eae5' } }, splitLine: { show: false } },
    yAxis: { type: 'value', name: axisUnit.value, nameTextStyle: { color: '#89948e', fontSize: 10 }, axisLabel: { color: '#89948e', fontSize: 10 }, splitLine: { lineStyle: { color: '#edf0ec' } } },
    series: [{ name: props.title, type: 'line', data, showSymbol: false, connectNulls: false, smooth: 0.18, lineStyle: { width: 2, color: props.unit === 'cores' ? '#25815d' : '#3977a1' }, areaStyle: { color: props.unit === 'cores' ? 'rgba(39,129,95,.08)' : 'rgba(57,119,161,.08)' } }],
  }
})
</script>

<template>
  <section class="panel monitor-chart-panel">
    <div class="panel-header"><div><div class="eyebrow">{{ rangeLabel || 'HISTORY / PROMETHEUS' }}</div><h2>{{ title }}</h2></div><span class="panel-caption">{{ axisUnit }}</span></div>
    <el-skeleton v-if="loading" :rows="5" animated class="chart-skeleton" />
    <el-alert v-else-if="error" :title="`历史数据不可用：${error}`" type="error" :closable="false" show-icon class="table-alert" />
    <div v-else-if="!points.length" class="chart-empty">暂无监控数据</div>
    <VChart v-else class="monitor-chart" :option="option" autoresize />
  </section>
</template>
