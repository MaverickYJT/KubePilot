<script setup lang="ts">
import { computed } from 'vue'
import { use } from 'echarts/core'
import { BarChart } from 'echarts/charts'
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import VChart from 'vue-echarts'
import type { NodeRecord } from '../types/api'
import { cpuMillicores, memoryMiB, nodeMetric } from '../utils/resources'

use([BarChart, GridComponent, LegendComponent, TooltipComponent, CanvasRenderer])
const props = defineProps<{ nodes: NodeRecord[] }>()

const option = computed(() => {
  const nodes = props.nodes.slice(0, 8)
  const cpuCapacity = nodes.map((node) => cpuMillicores(nodeMetric(node, 'cpu', 'capacity')))
  const cpuAllocatable = nodes.map((node) => cpuMillicores(nodeMetric(node, 'cpu', 'allocatable')))
  const memoryCapacity = nodes.map((node) => memoryMiB(nodeMetric(node, 'memory', 'capacity')))
  const memoryAllocatable = nodes.map((node) => memoryMiB(nodeMetric(node, 'memory', 'allocatable')))
  return {
    color: ['#c7d7cc', '#27815f'],
    tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
    legend: { bottom: 0, itemWidth: 9, itemHeight: 9, textStyle: { color: '#75817b', fontSize: 11 } },
    grid: [{ left: 52, right: 12, top: 28, height: '28%' }, { left: 52, right: 12, top: '59%', height: '26%' }],
    xAxis: [
      { type: 'value', name: 'vCPU', nameTextStyle: { color: '#89948e' }, axisLabel: { color: '#89948e' }, splitLine: { lineStyle: { color: '#edf0ec' } } },
      { type: 'value', name: 'GiB', gridIndex: 1, nameTextStyle: { color: '#89948e' }, axisLabel: { color: '#89948e' }, splitLine: { lineStyle: { color: '#edf0ec' } } },
    ],
    yAxis: [
      { type: 'category', data: nodes.map((node) => node.name), axisLabel: { color: '#68756e', width: 110, overflow: 'truncate' }, axisTick: { show: false }, axisLine: { show: false } },
      { type: 'category', gridIndex: 1, data: nodes.map((node) => node.name), axisLabel: { color: '#68756e', width: 110, overflow: 'truncate' }, axisTick: { show: false }, axisLine: { show: false } },
    ],
    series: [
      { name: 'Capacity', type: 'bar', data: cpuCapacity.map((v) => v / 1000), barMaxWidth: 10, itemStyle: { borderRadius: [0, 4, 4, 0] } },
      { name: 'Allocatable', type: 'bar', data: cpuAllocatable.map((v) => v / 1000), barMaxWidth: 10, itemStyle: { borderRadius: [0, 4, 4, 0] } },
      { name: 'Capacity', type: 'bar', xAxisIndex: 1, yAxisIndex: 1, data: memoryCapacity.map((v) => v / 1024), barMaxWidth: 10, itemStyle: { borderRadius: [0, 4, 4, 0] } },
      { name: 'Allocatable', type: 'bar', xAxisIndex: 1, yAxisIndex: 1, data: memoryAllocatable.map((v) => v / 1024), barMaxWidth: 10, itemStyle: { borderRadius: [0, 4, 4, 0] } },
    ],
  }
})
</script>

<template>
  <div v-if="!nodes.length" class="chart-empty">没有可展示的节点资源数据</div>
  <VChart v-else class="resource-chart" :option="option" autoresize />
</template>
