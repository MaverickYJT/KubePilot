<script setup lang="ts">
import { computed } from 'vue'
import { use } from 'echarts/core'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import VChart from 'vue-echarts'

use([BarChart, LineChart, GridComponent, TooltipComponent, LegendComponent, CanvasRenderer])

const props = withDefaults(defineProps<{ trend?: Array<Record<string, any>> }>(), { trend: () => [] })

const option = computed(() => {
  const buckets = props.trend || []
  const labels = buckets.map((b) => {
    const raw = b.bucket_start || (b.bucket_start_ms ? new Date(Number(b.bucket_start_ms)).toISOString() : '')
    const d = raw ? new Date(raw) : null
    return d && !Number.isNaN(d.getTime()) ? d.toLocaleTimeString('zh-CN', { hour12: false, hour: '2-digit', minute: '2-digit' }) : String(raw || '')
  })
  return {
    animation: false,
    tooltip: { trigger: 'axis' },
    legend: { top: 0, right: 0, textStyle: { fontSize: 10, color: '#6b7a70' } },
    grid: { left: 46, right: 20, top: 32, bottom: 28 },
    xAxis: { type: 'category', data: labels, axisLabel: { fontSize: 10, color: '#89948e' } },
    yAxis: { type: 'value', axisLabel: { fontSize: 10, color: '#89948e' }, splitLine: { lineStyle: { color: '#eef2ee' } } },
    series: [
      { name: '总事件数', type: 'bar', barMaxWidth: 22, itemStyle: { color: '#7ab893', borderRadius: [3, 3, 0, 0] }, data: buckets.map((b) => Number(b.count || 0)) },
      { name: 'Warning 数', type: 'line', smooth: true, itemStyle: { color: '#d9534f' }, data: buckets.map((b) => Number(b.warning_count || 0)) },
    ],
  }
})
</script>

<template>
  <div class="trend-box">
    <VChart v-if="trend.length" :option="option" autoresize style="width:100%;height:210px" />
    <div v-else class="chart-empty" style="height:210px">当前时间范围内暂无事件趋势数据</div>
  </div>
</template>
