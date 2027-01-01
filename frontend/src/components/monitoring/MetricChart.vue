<script setup lang="ts">
import { computed } from 'vue'
import { use } from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import VChart from 'vue-echarts'
import type { Sample } from '../../types/monitoring'
import { normalizeSamples } from '../../api/monitoring'
import { labelSummary } from '../../utils/observability'

export interface ChartSeriesInput {
  name?: string
  labels?: Record<string, string>
  samples: Sample[]
}

use([LineChart, GridComponent, TooltipComponent, LegendComponent, CanvasRenderer])
const props = withDefaults(defineProps<{
  title: string
  samples?: Sample[] | null
  unit?: string
  loading?: boolean
  error?: string
  rangeLabel?: string
  series?: ChartSeriesInput[]
}>(), { samples: null, unit: 'cores', loading: false, error: '', series: undefined })

const palette = ['#25815d', '#3977a1', '#d98b2b', '#8b5cf6', '#d9534f', '#0f9d8a', '#6366f1', '#8d6e63']
const legacy = computed(() => props.unit === 'cores' || props.unit === 'bytes')

const axisUnit = computed(() => {
  if (props.unit === 'bytes') return 'MiB'
  if (props.unit === 'percent') return '%'
  if (props.unit === 'seconds') return 's'
  return props.unit || ''
})

const scaleOf = computed(() => props.unit === 'bytes' ? 1 / 1024 ** 2 : 1)

function formatValue(value: number): string {
  if (!Number.isFinite(value)) return '—'
  if (props.unit === 'bytes') return value.toFixed(1)
  if (props.unit === 'cores') return value.toFixed(3)
  const abs = Math.abs(value)
  if (abs === 0) return '0'
  if (abs >= 1000) return value.toLocaleString('en-US', { maximumFractionDigits: 1 })
  if (abs >= 1) return value.toFixed(2)
  return value.toFixed(4)
}

const lines = computed<ChartSeriesInput[]>(() => {
  if (Array.isArray(props.series)) return props.series.filter((item) => normalizeSamples(item.samples).length > 0)
  return [{ name: props.title, samples: props.samples || [] }].filter((item) => normalizeSamples(item.samples).length > 0)
})
const hasData = computed(() => lines.value.length > 0)
const multi = computed(() => lines.value.length > 1)

const option = computed(() => {
  const scale = scaleOf.value
  return {
    animation: false,
    color: palette,
    legend: multi.value ? { type: 'scroll', top: 0, left: 0, right: 0, textStyle: { color: '#637168', fontSize: 10 } } : undefined,
    grid: { left: 64, right: 24, top: multi.value ? 38 : 24, bottom: 36 },
    tooltip: { trigger: 'axis', valueFormatter: (value: number) => `${formatValue(Number(value))} ${axisUnit.value}`.trim() },
    xAxis: { type: 'time', axisLabel: { color: '#89948e', fontSize: 10 }, axisLine: { lineStyle: { color: '#e5eae5' } }, splitLine: { show: false } },
    yAxis: { type: 'value', name: axisUnit.value, nameTextStyle: { color: '#89948e', fontSize: 10 }, axisLabel: { color: '#89948e', fontSize: 10 }, splitLine: { lineStyle: { color: '#edf0ec' } } },
    series: lines.value.map((line, index) => ({
      name: line.name || labelSummary(line.labels) || props.title,
      type: 'line',
      data: normalizeSamples(line.samples).map((sample) => [new Date(sample.timestamp).getTime(), sample.value * scale]),
      showSymbol: !legacy.value && normalizeSamples(line.samples).length === 1,
      symbolSize: 6,
      connectNulls: false,
      smooth: 0.18,
      lineStyle: { width: 2 },
      areaStyle: !multi.value && legacy.value ? { color: props.unit === 'cores' ? 'rgba(39,129,95,.08)' : 'rgba(57,119,161,.08)' } : undefined,
      itemStyle: index === 0 && !multi.value && legacy.value ? { color: props.unit === 'cores' ? '#25815d' : '#3977a1' } : undefined,
    })),
  }
})
</script>

<template>
  <section class="panel monitor-chart-panel">
    <div class="panel-header"><div><div class="eyebrow">{{ rangeLabel || 'HISTORY / PROMETHEUS' }}</div><h2>{{ title }}</h2></div><span class="panel-caption">{{ axisUnit }}</span></div>
    <el-skeleton v-if="loading" :rows="5" animated class="chart-skeleton" />
    <el-alert v-else-if="error" :title="`历史数据不可用：${error}`" type="error" :closable="false" show-icon class="table-alert" />
    <div v-else-if="!hasData" class="chart-empty">暂无监控数据</div>
    <VChart v-else class="monitor-chart" :option="option" autoresize />
  </section>
</template>
