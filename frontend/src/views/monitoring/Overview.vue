<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { errorMessage } from '../../api/http'
import { fetchMonitoringHistory, fetchMonitoringOverview } from '../../api/monitoring'
import { fetchNodes } from '../../api/kubernetes'
import MetricCard from '../../components/monitoring/MetricCard.vue'
import MetricChart from '../../components/monitoring/MetricChart.vue'
import TimeRangeSelector from '../../components/monitoring/TimeRangeSelector.vue'
import type { ClusterOverview, MonitoringRange, Sample } from '../../types/monitoring'

const overview = ref<ClusterOverview | null>(null)
const overviewLoading = ref(false)
const overviewError = ref('')
const nodes = ref<{ name: string; ready: boolean }[]>([])
const nodesError = ref('')
const range = ref<MonitoringRange>('1h')
const cpuSamples = ref<Sample[] | null>(null)
const memorySamples = ref<Sample[] | null>(null)
const cpuLoading = ref(false)
const memoryLoading = ref(false)
const cpuError = ref('')
const memoryError = ref('')
const refreshInterval = ref(0)
let overviewRequestId = 0
let historyRequestId = 0
let refreshTimer: ReturnType<typeof setInterval> | undefined
let disposed = false
let overviewInFlight = false
let nodesRequest: Promise<void> | null = null

const rangeLabel = computed(() => ({ '1h': '过去 1 小时', '6h': '过去 6 小时', '24h': '过去 24 小时', '7d': '过去 7 天' }[range.value]))
const overviewMetrics = computed(() => overview.value ? [
  { label: 'Node 总数', value: overview.value.node_count, unit: 'count' as const, tone: 'green' as const },
  { label: 'Ready Node', value: overview.value.ready_node_count, unit: 'count' as const, tone: 'green' as const },
  { label: 'Pod 总数', value: overview.value.pod_count, unit: 'count' as const, tone: 'blue' as const },
  { label: 'Running Pod', value: overview.value.running_pod_count, unit: 'count' as const, tone: 'green' as const },
  { label: 'Pending Pod', value: overview.value.pending_pod_count, unit: 'count' as const, tone: 'amber' as const },
] : [])

async function loadOverview() {
  if (overviewInFlight || disposed) return
  overviewInFlight = true
  const currentRequest = ++overviewRequestId
  overviewLoading.value = true
  overviewError.value = ''
  try {
    const result = await fetchMonitoringOverview()
    if (!disposed && currentRequest === overviewRequestId) overview.value = result
  } catch (reason) {
    if (!disposed && currentRequest === overviewRequestId) overviewError.value = errorMessage(reason)
  } finally {
    if (!disposed && currentRequest === overviewRequestId) overviewLoading.value = false
    overviewInFlight = false
  }
}

async function loadHistory(selectedRange: MonitoringRange) {
  const currentRequest = ++historyRequestId
  cpuSamples.value = null
  memorySamples.value = null
  cpuError.value = ''
  memoryError.value = ''
  cpuLoading.value = true
  memoryLoading.value = true
  try {
    if (!nodes.value.length && !nodesError.value) {
      nodesRequest ||= fetchNodes().then((items) => {
        nodes.value = items.map((node) => ({ name: node.name, ready: node.status?.toLowerCase() === 'ready' }))
      }).catch((reason) => {
        nodesError.value = errorMessage(reason)
        throw reason
      }).finally(() => { nodesRequest = null })
      await nodesRequest
    }
    if (disposed || currentRequest !== historyRequestId) return
    if (nodesError.value) {
      cpuError.value = nodesError.value
      memoryError.value = nodesError.value
      return
    }
    if (!nodes.value.length) {
      cpuSamples.value = []
      memorySamples.value = []
      return
    }
    const end = new Date()
    const start = new Date(end.getTime() - ({ '1h': 3600, '6h': 21600, '24h': 86400, '7d': 604800 }[selectedRange] * 1000))
    const queryMetric = async (metric: 'node_cpu' | 'node_memory') => {
      const results = await Promise.all(nodes.value.map((node) => fetchMonitoringHistory({ metric, range: selectedRange, node: node.name, start: start.toISOString(), end: end.toISOString() })))
      const byTimestamp = new Map<number, number>()
      const presentAt = new Map<number, number>()
      results.forEach((result, index) => result.samples.forEach((sample) => {
        const timestamp = new Date(sample.timestamp).getTime()
        const value = Number(sample.value)
        if (Number.isFinite(timestamp) && Number.isFinite(value)) {
          byTimestamp.set(timestamp, (byTimestamp.get(timestamp) || 0) + value)
          presentAt.set(timestamp, (presentAt.get(timestamp) || 0) + 1)
        }
      }))
      return [...byTimestamp.entries()].sort(([left], [right]) => left - right).flatMap(([timestamp, value]) => presentAt.get(timestamp) === nodes.value.length ? [{ timestamp: new Date(timestamp).toISOString(), value }] : [])
    }
    const results = await Promise.allSettled([queryMetric('node_cpu'), queryMetric('node_memory')])
    if (disposed || currentRequest !== historyRequestId) return
    const [cpuResult, memoryResult] = results
    if (cpuResult.status === 'fulfilled') cpuSamples.value = cpuResult.value
    else cpuError.value = errorMessage(cpuResult.reason)
    if (memoryResult.status === 'fulfilled') memorySamples.value = memoryResult.value
    else memoryError.value = errorMessage(memoryResult.reason)
  } catch (reason) {
    if (!disposed && currentRequest === historyRequestId) {
      cpuError.value = errorMessage(reason)
      memoryError.value = errorMessage(reason)
    }
  } finally {
    if (!disposed && currentRequest === historyRequestId) {
      cpuLoading.value = false
      memoryLoading.value = false
    }
  }
}

function setRefresh(value: number) {
  refreshInterval.value = value
  if (refreshTimer) clearInterval(refreshTimer)
  refreshTimer = undefined
  if (value) refreshTimer = setInterval(() => { void loadOverview() }, value * 1000)
}

watch(range, (selectedRange) => { void loadHistory(selectedRange) })
void loadOverview()
void loadHistory(range.value)
onBeforeUnmount(() => {
  disposed = true
  overviewRequestId += 1
  historyRequestId += 1
  if (refreshTimer) clearInterval(refreshTimer)
})
</script>

<template>
  <div class="page-heading">
    <div><div class="eyebrow">MONITORING / CLUSTER OVERVIEW</div><h1>集群监控 <span class="heading-period">Prometheus</span></h1><p class="page-subtitle">集群容量、当前使用量与历史资源趋势；实际用量与 Kubernetes 配置资源分别展示。</p></div>
    <div class="monitoring-actions">
      <el-select :model-value="refreshInterval" class="refresh-interval" aria-label="自动刷新间隔" @update:model-value="setRefresh(Number($event))">
        <el-option label="自动刷新：关闭" :value="0" /><el-option label="自动刷新：30 秒" :value="30" /><el-option label="自动刷新：60 秒" :value="60" />
      </el-select>
      <el-button class="refresh-button" :loading="overviewLoading" @click="loadOverview"><el-icon><Refresh /></el-icon>手动刷新</el-button>
    </div>
  </div>

  <el-alert v-if="overviewError" :title="`监控概览不可用：${overviewError}`" type="error" :closable="false" show-icon class="table-alert" />
  <el-skeleton v-if="overviewLoading && !overview" :rows="3" animated />
  <template v-else-if="overview">
    <section class="overview-metrics">
      <MetricCard v-for="metric in overviewMetrics" :key="metric.label" :label="metric.label" :value="metric.value" :unit="metric.unit" :tone="metric.tone" />
    </section>
    <section class="monitor-resource-section">
      <div class="monitor-section-heading"><div><div class="eyebrow">CAPACITY / ALLOCATABLE / USAGE</div><h2>CPU 资源</h2></div><span class="unit-note">单位：cores · Usage 为 Prometheus 实际采集值</span></div>
      <div class="monitor-metric-grid">
        <MetricCard label="CPU Capacity" :metric="overview.cpu_capacity" unit="cores" tone="blue" />
        <MetricCard label="CPU Allocatable" :metric="overview.cpu_allocatable" unit="cores" tone="green" />
        <MetricCard label="CPU Usage" :metric="overview.cpu_usage" unit="cores" tone="amber" />
      </div>
      <div class="monitor-section-heading memory-heading"><div><div class="eyebrow">CAPACITY / ALLOCATABLE / USAGE</div><h2>Memory 资源</h2></div><span class="unit-note">原始单位 bytes，显示 MiB / GiB</span></div>
      <div class="monitor-metric-grid">
        <MetricCard label="Memory Capacity" :metric="overview.memory_capacity" unit="bytes" tone="blue" />
        <MetricCard label="Memory Allocatable" :metric="overview.memory_allocatable" unit="bytes" tone="green" />
        <MetricCard label="Memory Usage" :metric="overview.memory_usage" unit="bytes" tone="amber" />
      </div>
    </section>
  </template>
  <el-empty v-else-if="!overviewLoading && !overviewError" description="暂无监控数据" />

  <section class="panel overview-history-panel">
    <div class="panel-header"><div><div class="eyebrow">HISTORICAL / PROMETHEUS</div><h2>资源使用趋势</h2></div><TimeRangeSelector v-model="range" /></div>
    <div class="monitor-history-grid">
      <MetricChart title="集群 CPU Usage" :samples="cpuSamples" unit="cores" :loading="cpuLoading" :error="cpuError" :range-label="rangeLabel" />
      <MetricChart title="集群 Memory Usage" :samples="memorySamples" unit="bytes" :loading="memoryLoading" :error="memoryError" :range-label="rangeLabel" />
    </div>
  </section>
</template>
