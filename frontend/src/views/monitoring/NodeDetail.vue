<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { fetchMonitoringHistory, fetchNodeMonitoring } from '../../api/monitoring'
import MetricCard from '../../components/monitoring/MetricCard.vue'
import MetricChart from '../../components/monitoring/MetricChart.vue'
import TimeRangeSelector from '../../components/monitoring/TimeRangeSelector.vue'
import type { MonitoringRange, NodeMonitoring, Sample } from '../../types/monitoring'

const route = useRoute()
const nodeName = computed(() => {
  const value = route.params.nodeName
  return Array.isArray(value) ? value[0] ?? '' : value ?? ''
})
const range = ref<MonitoringRange>('1h')
const monitoring = ref<NodeMonitoring | null>(null)
const monitoringLoading = ref(false)
const monitoringError = ref('')
const cpuSamples = ref<Sample[] | null>(null)
const memorySamples = ref<Sample[] | null>(null)
const cpuHistoryLoading = ref(false)
const memoryHistoryLoading = ref(false)
const cpuHistoryError = ref('')
const memoryHistoryError = ref('')
let monitoringRequestId = 0
let historyRequestId = 0
let disposed = false

const errorMessage = (reason: unknown) => reason instanceof Error ? reason.message : String(reason)
const rangeLabel = computed(() => ({ '1h': '过去 1 小时', '6h': '过去 6 小时', '24h': '过去 24 小时', '7d': '过去 7 天' }[range.value]))

async function loadMonitoring(node: string) {
  const currentRequest = ++monitoringRequestId
  monitoring.value = null
  monitoringError.value = ''
  monitoringLoading.value = true
  try {
    const result = await fetchNodeMonitoring(node)
    if (!disposed && currentRequest === monitoringRequestId) monitoring.value = result
  } catch (reason) {
    if (!disposed && currentRequest === monitoringRequestId) monitoringError.value = errorMessage(reason)
  } finally {
    if (!disposed && currentRequest === monitoringRequestId) monitoringLoading.value = false
  }
}

async function loadHistory(node: string, selectedRange: MonitoringRange) {
  const currentRequest = ++historyRequestId
  cpuSamples.value = null
  memorySamples.value = null
  cpuHistoryError.value = ''
  memoryHistoryError.value = ''
  cpuHistoryLoading.value = true
  memoryHistoryLoading.value = true
  const results = await Promise.allSettled([
    fetchMonitoringHistory({ metric: 'node_cpu', range: selectedRange, node }),
    fetchMonitoringHistory({ metric: 'node_memory', range: selectedRange, node }),
  ])
  if (disposed || currentRequest !== historyRequestId) return
  const [cpuResult, memoryResult] = results
  if (cpuResult.status === 'fulfilled') cpuSamples.value = cpuResult.value.samples
  else cpuHistoryError.value = errorMessage(cpuResult.reason)
  if (memoryResult.status === 'fulfilled') memorySamples.value = memoryResult.value.samples
  else memoryHistoryError.value = errorMessage(memoryResult.reason)
  cpuHistoryLoading.value = false
  memoryHistoryLoading.value = false
}

watch(nodeName, (node) => {
  if (!node) return
  loadMonitoring(node)
  loadHistory(node, range.value)
}, { immediate: true })
watch(range, (selectedRange) => {
  if (nodeName.value) loadHistory(nodeName.value, selectedRange)
})
onBeforeUnmount(() => {
  disposed = true
  monitoringRequestId += 1
  historyRequestId += 1
})
</script>

<template>
  <div class="page-heading">
    <div>
      <div class="eyebrow">INFRASTRUCTURE / NODE DETAIL</div>
      <h1>{{ nodeName || '节点' }} <span class="heading-period">实时监控</span></h1>
      <p class="page-subtitle">节点当前 CPU、内存资源与历史使用趋势。</p>
    </div>
    <RouterLink class="text-link" to="/monitoring/nodes">返回节点列表</RouterLink>
  </div>

  <el-alert v-if="monitoringError" :title="`节点当前监控数据不可用：${monitoringError}`" type="error" :closable="false" show-icon class="table-alert" />
  <el-skeleton v-if="monitoringLoading" :rows="2" animated />
  <section v-else-if="monitoring" class="monitor-detail">
    <div class="monitor-section-heading">
      <div><div class="eyebrow">CURRENT / CPU</div><h2>CPU 资源</h2></div>
      <span class="panel-caption">{{ monitoring?.node_name || nodeName }}</span>
    </div>
    <div class="monitor-metric-grid">
      <MetricCard label="CPU 容量" :metric="monitoring?.cpu_capacity" unit="cores" tone="blue" />
      <MetricCard label="CPU 可分配" :metric="monitoring?.cpu_allocatable" unit="cores" tone="green" />
      <MetricCard label="CPU 使用量" :metric="monitoring?.cpu_usage" unit="cores" tone="amber" />
    </div>
    <div class="monitor-section-heading">
      <div><div class="eyebrow">CURRENT / MEMORY</div><h2>内存资源</h2></div>
      <span class="panel-caption">{{ monitoring?.memory_usage.sample_time ? `采样于 ${new Date(monitoring.memory_usage.sample_time).toLocaleTimeString('zh-CN')}` : '当前采样' }}</span>
    </div>
    <div class="monitor-metric-grid">
      <MetricCard label="内存容量" :metric="monitoring?.memory_capacity" unit="bytes" tone="blue" />
      <MetricCard label="内存可分配" :metric="monitoring?.memory_allocatable" unit="bytes" tone="green" />
      <MetricCard label="内存使用量" :metric="monitoring?.memory_usage" unit="bytes" tone="amber" />
    </div>
  </section>

  <section class="panel monitoring-history-panel">
    <div class="panel-header">
      <div><div class="eyebrow">HISTORY / PROMETHEUS QUERY</div><h2>历史趋势</h2></div>
      <TimeRangeSelector v-model="range" />
    </div>
    <div class="monitor-history-grid">
      <MetricChart title="CPU 使用量" :samples="cpuSamples" unit="cores" :loading="cpuHistoryLoading" :error="cpuHistoryError" :range-label="rangeLabel" />
      <MetricChart title="内存使用量" :samples="memorySamples" unit="bytes" :loading="memoryHistoryLoading" :error="memoryHistoryError" :range-label="rangeLabel" />
    </div>
  </section>
</template>
